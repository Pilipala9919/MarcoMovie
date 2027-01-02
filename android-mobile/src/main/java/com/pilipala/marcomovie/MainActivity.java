package com.pilipala.marcomovie;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.util.LruCache;
import android.view.*;
import android.widget.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Independent first native build. No original APK code or artwork is embedded. */
public final class MainActivity extends Activity {
    static final int WHITE = 0xfff5f5f7, MUTED = 0xffa1a1aa, DARK = 0xff101013;
    final Handler ui = new Handler(Looper.getMainLooper());
    int cloudFilePlaySequence;

    private static ExecutorService createTimeoutFixedPool(int threads, final String name) {
        ThreadPoolExecutor exec =
                new ThreadPoolExecutor(
                        threads,
                        threads,
                        30L,
                        TimeUnit.SECONDS,
                        new LinkedBlockingQueue<Runnable>(),
                        r -> {
                            Thread t = new Thread(r, name);
                            t.setDaemon(true);
                            return t;
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    final ExecutorService worker = createTimeoutFixedPool(8, "mm-worker");
    final ExecutorService details = createTimeoutFixedPool(16, "mm-details");
    final ExecutorService raceCoord = createTimeoutFixedPool(4, "mm-race");
    final DetailCache detailCache = new DetailCache();
    final SingleFlight<String> detailFlights = new SingleFlight<>();
    Future<?> detailPrefetch;
    final List<Future<?>> pageRequests = new ArrayList<>();
    final ExecutorService artwork = createTimeoutFixedPool(8, "mm-artwork");
    final List<Future<?>> artworkRequests = new ArrayList<>();
    final ExecutorService phoneticWork = createTimeoutFixedPool(1, "mm-phonetic");
    final LinkedHashSet<String> pendingTitles = new LinkedHashSet<>();
    final Runnable learnPendingTitles = this::learnPendingTitles;

    void learnPendingTitles() {
        SourceController.learnPendingTitles(this);
    }

    UpdateScreen updateScreen;
    final Runnable automaticUpdate =
            new Runnable() {
                public void run() {
                    if (!foreground) return;
                    if (current != null && current.home && appDialog == null) {
                        UpdateManager updates = UpdateManager.get(MainActivity.this);
                        updates.automatic();
                        if (updates.consumeNotice()) toast("发现新版，可在设置 → 软件更新查看");
                    }
                    ui.postDelayed(this, 60000);
                }
            };
    PlaybackLoading playbackLoading;
    View playbackLoadingFocus;
    int playbackResolveSerial;
    Future<?> playbackResolveFuture;
    Runnable playbackResolveWatchdog;
    GlobalSearchScreen searchScreen;
    Dialog sourceDialog, accountDialog;
    MagnetStream magnetStream;
    // Assets only. Never publish an Activity's learned/private index into this template.
    private static volatile PhoneticSearchIndex sharedPhoneticDictionary;
    volatile PhoneticSearchIndex phonetic;
    final CountDownLatch phoneticReady = new CountDownLatch(1);
    ConfigStore configStore;
    PhoneConfigDialog phoneConfig;
    CastService castService;
    SpiderGatewayServer spiderGateway;
    LiveSession liveSession;
    final Runnable tuneLiveNumber = this::commitLiveNumber;
    LocalProxy localProxy;
    WebResolver webResolver;
    PlaybackControls playbackControls;
    TvMarkerHost markerHost;
    Cms.Line activeLine;
    Cms.Episode activeEpisode;
    // A guest choice lasts only while viewing this title and line.
    int biliAuthRequest;
    int biliGuestGeneration = -1;
    java.lang.ref.WeakReference<Cms.Line> biliGuestLine = new java.lang.ref.WeakReference<>(null);
    int resumeAt;
    WatchHistory.Entry playingBookmark;
    WatchHistory.Entry historyFallbackBookmark;
    volatile boolean historyFallbackInFlight;
    String migratingHistoryOldKey;
    long lastBookmarkSave;
    final ArrayDeque<Screen> back = new ArrayDeque<>();
    final LruCache<String, Bitmap> images =
            new LruCache<String, Bitmap>(10 * 1024 * 1024) {
                protected int sizeOf(String k, Bitmap b) {
                    return b.getByteCount();
                }
            };
    final HomeKeyTracker homeKeys = new HomeKeyTracker();
    Screen shortcutScreen;

    static final class GlassFreezeController implements PlayerTransitionHelper.GlassFreezeCallback {
        private static final class DeferredFrame {
            final GlassFreezeFrameLayout host;
            final Runnable ready;

            DeferredFrame(GlassFreezeFrameLayout host, Runnable ready) {
                this.host = host;
                this.ready = ready;
            }
        }

        private int freezeDepth;
        private final Runnable onUnfreeze;
        private final List<DeferredFrame> deferredFrames = new ArrayList<>();

        GlassFreezeController(Runnable onUnfreeze) {
            this.onUnfreeze = onUnfreeze;
        }

        @Override
        public void setGlassFrozen(boolean frozen) {
            List<DeferredFrame> toResume = null;
            boolean unfroze = false;
            synchronized (this) {
                if (frozen) {
                    freezeDepth++;
                } else if (freezeDepth > 0) {
                    freezeDepth--;
                    if (freezeDepth == 0) {
                        unfroze = true;
                        if (!deferredFrames.isEmpty()) {
                            toResume = new ArrayList<>(deferredFrames);
                            deferredFrames.clear();
                        }
                    }
                }
            }
            if (unfroze) {
                if (onUnfreeze != null) {
                    onUnfreeze.run();
                }
                resumeDeferred(toResume);
            }
        }

        void forceUnfreeze() {
            List<DeferredFrame> toResume = null;
            boolean unfroze = false;
            synchronized (this) {
                if (freezeDepth > 0) {
                    freezeDepth = 0;
                    unfroze = true;
                    if (!deferredFrames.isEmpty()) {
                        toResume = new ArrayList<>(deferredFrames);
                        deferredFrames.clear();
                    }
                }
            }
            if (unfroze) {
                if (onUnfreeze != null) {
                    onUnfreeze.run();
                }
                resumeDeferred(toResume);
            }
        }

        synchronized boolean isFrozen() {
            return freezeDepth > 0;
        }

        /**
         * Preserves real user {@code Prefs.REDUCED_TRANSPARENCY} without forcing frozen glass
         * surfaces to snap from their cached blurred {@code material} bitmaps to solid {@code
         * DARK_TINT}. Backdrop resampling is intercepted via {@link GlassFreezeFrameLayout} ({@link
         * com.pilipala.glass.GlassworkSurface.FrameSource}).
         */
        boolean shouldReduceTransparency(boolean userReducedTransparency) {
            return userReducedTransparency;
        }

        boolean deferCaptureIfFrozen(GlassFreezeFrameLayout host, Runnable ready) {
            if (ready == null) return false;
            synchronized (this) {
                if (freezeDepth <= 0) {
                    return false;
                }
                deferredFrames.add(new DeferredFrame(host, ready));
                return true;
            }
        }

        synchronized void clearDeferredForHost(GlassFreezeFrameLayout host) {
            for (int i = deferredFrames.size() - 1; i >= 0; i--) {
                if (deferredFrames.get(i).host == host) {
                    deferredFrames.remove(i);
                }
            }
        }

        synchronized int getDeferredCaptureCount() {
            return deferredFrames.size();
        }

        private void resumeDeferred(List<DeferredFrame> toResume) {
            if (toResume == null) return;
            for (int i = 0; i < toResume.size(); i++) {
                DeferredFrame item = toResume.get(i);
                if (isFrozen()) {
                    synchronized (this) {
                        for (int j = i; j < toResume.size(); j++) {
                            deferredFrames.add(toResume.get(j));
                        }
                    }
                    return;
                }
                item.host.dispatchUnfrozenFrame(item.ready);
            }
        }
    }

    /**
     * Root backdrop container implementing {@link com.pilipala.glass.GlassworkSurface.FrameSource}
     * so transitions freeze backdrop resampling before bitmap capture/blur while keeping existing
     * cached {@code material} bitmaps rendered smoothly on every child view (including independent
     * API 23+ hardware DisplayLists) and keeping {@code target.getBackground() instanceof
     * GlassworkSurface} intact.
     */
    static class GlassFreezeFrameLayout extends FrameLayout
            implements com.pilipala.glass.GlassworkSurface.FrameSource {
        private final GlassFreezeController freezeController;

        GlassFreezeFrameLayout(Context context, GlassFreezeController freezeController) {
            super(context);
            this.freezeController = freezeController;
        }

        @Override
        public void prepareGlassFrame(Runnable ready) {
            if (ready == null) return;
            if (freezeController != null && freezeController.deferCaptureIfFrozen(this, ready)) {
                return;
            }
            dispatchUnfrozenFrame(ready);
        }

        @Override
        public boolean glassFrameAdvancing() {
            if (freezeController != null && freezeController.isFrozen()) {
                return false;
            }
            com.pilipala.glass.GlassworkSurface.FrameSource child = findDescendantFrameSource(this);
            return child != null && child.glassFrameAdvancing();
        }

        void dispatchUnfrozenFrame(Runnable ready) {
            if (ready == null) return;
            com.pilipala.glass.GlassworkSurface.FrameSource child = findDescendantFrameSource(this);
            if (child != null) {
                child.prepareGlassFrame(ready);
            } else {
                ready.run();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            if (freezeController != null) {
                freezeController.clearDeferredForHost(this);
            }
            super.onDetachedFromWindow();
        }

        private static com.pilipala.glass.GlassworkSurface.FrameSource findDescendantFrameSource(
                ViewGroup group) {
            if (group == null) return null;
            for (int i = 0; i < group.getChildCount(); i++) {
                com.pilipala.glass.GlassworkSurface.FrameSource found =
                        findFrameSourceInSubtree(group.getChildAt(i));
                if (found != null) return found;
            }
            return null;
        }

        private static com.pilipala.glass.GlassworkSurface.FrameSource findFrameSourceInSubtree(
                View view) {
            if (view == null || view.getVisibility() != View.VISIBLE) return null;
            if (view instanceof com.pilipala.glass.GlassworkSurface.FrameSource) {
                return (com.pilipala.glass.GlassworkSurface.FrameSource) view;
            }
            if (view instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) view;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    com.pilipala.glass.GlassworkSurface.FrameSource found =
                            findFrameSourceInSubtree(vg.getChildAt(i));
                    if (found != null) return found;
                }
            }
            return null;
        }
    }

    FrameLayout newGlassBackdropRoot() {
        return new GlassFreezeFrameLayout(this, glassFreezeController);
    }

    final GlassFreezeController glassFreezeController =
            new GlassFreezeController(this::invalidateGlassBackdrop);

    private void invalidateGlassBackdrop() {
        if (root != null) {
            com.pilipala.glass.GlassworkSurface.invalidateBackdrop(root);
        }
    }

    Rect pendingDetailOrigin;
    PlayerTransitionHelper.TransitionHandle activeTransition;
    boolean pendingPlayerTransition;
    int transitionSerial;
    OnboardingScreen activeOnboarding;
    AuroraSurfaceView onboardingAurora;
    final Map<ViewGroup, Integer> savedOnboardingFocusability = new IdentityHashMap<>();
    final Map<View, Boolean> savedOnboardingViewFocusable = new IdentityHashMap<>();
    StartupIntro startupIntro;
    boolean introSkipKey;
    HomeAmbient homeAmbient;
    HomeDock homeDock;
    FrameLayout root;
    LinearLayout body;
    ScrollView scroll;
    volatile Screen current;
    volatile Cms.Config config;
    volatile android.content.SharedPreferences prefs;
    volatile boolean privateMode, switchingPrivacy;

    @Override
    public File getFilesDir() {
        File base = super.getFilesDir();
        if (!privateMode) return base;
        File scoped = new File(base, "private-space");
        scoped.mkdirs();
        return scoped;
    }

    @Override
    public File getCacheDir() {
        File base = super.getCacheDir();
        if (!privateMode) return base;
        File scoped = new File(base, "private-space");
        scoped.mkdirs();
        return scoped;
    }

    static final int REQ_STORAGE_PERMISSION = 1409;
    static final int REQ_CAMERA_PERMISSION = 1410;
    static final int REQ_PICK_QR_IMAGE = 1411;
    static final int REQ_PICK_BADGE_PACK = 1412;
    private Runnable pendingStorageAction;
    private Runnable pendingCameraAction;
    private MobileQrScannerDialog.UriCallback pendingQrImageCallback;
    private MobileQrScannerDialog.UriCallback pendingBadgePackCallback;

    static boolean isManageAllFilesAction(String action) {
        return "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION".equals(action)
                || "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION".equals(action);
    }

    static List<String> storagePermissionFallbackActions(int sdkInt) {
        List<String> actions = new ArrayList<>();
        if (sdkInt >= 30) {
            actions.add("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION");
            actions.add("android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION");
        }
        actions.add(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        return actions;
    }

    boolean hasFullStoragePermission() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                if (android.os.Environment.isExternalStorageManager()) return true;
            } catch (Throwable ignored) {
            }
            return false;
        }
        if (Build.VERSION.SDK_INT >= 23) {
            return super.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED
                    && super.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    boolean hasLegacyStorageWritePermission() {
        if (hasFullStoragePermission()) return true;
        if (Build.VERSION.SDK_INT >= 23
                && super.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            File tvDir = new File(android.os.Environment.getExternalStorageDirectory(), "TV");
            if (!tvDir.exists()) tvDir.mkdirs();
            if (!tvDir.isDirectory() || !tvDir.canWrite()) return false;
            File probe = new File(tvDir, ".mm_perm_probe");
            if (probe.createNewFile() || probe.exists()) {
                probe.delete();
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    String storagePermissionStatusText() {
        if (hasFullStoragePermission()) return "已授权（扫码 Cookie 可正常保存）";
        if (hasLegacyStorageWritePermission()) return "已授权文件读写（部分扩展可能仍需「管理所有文件」）";
        return Build.VERSION.SDK_INT >= 30
                ? "未开启「管理所有文件」权限，扫码 Cookie 可能无法保存"
                : "未开启存储权限，扫码 Cookie 可能无法保存";
    }

    void requestRuntimeStoragePermission(Runnable onAfter) {
        pendingStorageAction = onAfter;
        if (Build.VERSION.SDK_INT < 23) {
            CspEngine.prepareHostStorage(getApplication());
            Runnable next = pendingStorageAction;
            pendingStorageAction = null;
            if (next != null) next.run();
            return;
        }
        if (super.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED
                && super.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            CspEngine.prepareHostStorage(getApplication());
            Runnable next = pendingStorageAction;
            pendingStorageAction = null;
            if (next != null) next.run();
            return;
        }
        try {
            requestPermissions(
                    new String[] {
                        android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                    },
                    REQ_STORAGE_PERMISSION);
        } catch (Throwable t) {
            AppLog.w("StoragePerm", "requestPermissions failed", t);
            pendingStorageAction = null;
            openTvStoragePermissionSettings();
        }
    }

    boolean openTvStoragePermissionSettings() {
        android.net.Uri pkgUri = android.net.Uri.parse("package:" + getPackageName());
        for (String action : storagePermissionFallbackActions(Build.VERSION.SDK_INT)) {
            Intent intent =
                    "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION".equals(action)
                            ? new Intent(action)
                            : new Intent(action, pkgUri);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                if (intent.resolveActivity(getPackageManager()) == null) continue;
                super.startActivity(intent, null);
                if (android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action)) {
                    toast("请在「权限 → 文件和媒体 / 存储」中选择「始终允许」，完成后按返回键");
                } else {
                    toast("请开启 Marco Movie 的「允许管理所有文件」开关，完成后按返回键");
                }
                return true;
            } catch (Throwable ignored) {
            }
        }
        toast("当前电视系统未开放文件管理设置页，正在申请应用存储权限…");
        requestRuntimeStoragePermission(null);
        return false;
    }

    void ensureStoragePermissionForNetdisk(final Runnable proceed) {
        if (proceed == null) return;
        // Mobile uses app-private SecureStorage + files/TV + externalFilesDir/TV and MUST
        // complete login, restart, and playback even when external storage permission is denied.
        if (!isTvDevice()) {
            CspEngine.prepareHostStorage(getApplication());
            proceed.run();
            return;
        }
        if (hasFullStoragePermission()) {
            CspEngine.prepareHostStorage(getApplication());
            proceed.run();
            return;
        }
        if (Build.VERSION.SDK_INT < 30) {
            requestRuntimeStoragePermission(proceed);
            return;
        }
        if (hasLegacyStorageWritePermission()) {
            CspEngine.prepareHostStorage(getApplication());
            proceed.run();
            return;
        }
        new AppDialog.Builder(this)
                .setTitle("需要存储权限以保存扫码 Cookie")
                .setMessage(
                        "网盘扫码登录获得的 Cookie 需要写入本机存储目录（/sdcard/TV），未授权时电视端会提示无法保存。\n\n"
                                + "• Android 11 及以上电视：点击「开启文件权限」并在系统页中允许「管理所有文件」或「权限 → 文件和媒体 → 始终允许」\n"
                                + "• 若电视精简了系统设置页，可点击「快速申请读写」尝试系统授权弹窗")
                .setPositiveButton("开启文件权限", (d, w) -> openTvStoragePermissionSettings())
                .setNeutralButton("快速申请读写", (d, w) -> requestRuntimeStoragePermission(proceed))
                .setNegativeButton("仍要继续", (d, w) -> proceed.run())
                .show();
    }

    @Override
    public void startActivity(Intent intent, Bundle options) {
        if (intent != null && isManageAllFilesAction(intent.getAction())) {
            try {
                if (intent.resolveActivity(getPackageManager()) != null) {
                    super.startActivity(intent, options);
                    return;
                }
            } catch (Throwable ignored) {
            }
            if (openTvStoragePermissionSettings()) {
                return;
            }
        }
        super.startActivity(intent, options);
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_PERMISSION) {
            boolean granted = false;
            if (grantResults != null && grantResults.length > 0) {
                granted = true;
                for (int r : grantResults) {
                    if (r != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        granted = false;
                        break;
                    }
                }
            }
            if (granted) {
                CspEngine.prepareHostStorage(getApplication());
                toast("存储权限已开启，现在可正常保存扫码 Cookie");
            } else {
                toast("未获得存储权限，可在系统「应用详情 → 权限 → 存储」中手动开启");
            }
            Runnable next = pendingStorageAction;
            pendingStorageAction = null;
            if (next != null) ui.post(next);
        } else if (requestCode == REQ_CAMERA_PERMISSION) {
            boolean granted =
                    grantResults != null
                            && grantResults.length > 0
                            && grantResults[0]
                                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!granted) {
                toast("未开启相机权限，可从相册选二维码图片或粘贴链接");
            }
            Runnable next = pendingCameraAction;
            pendingCameraAction = null;
            if (next != null) ui.post(next);
        }
    }

    @Override
    public int checkSelfPermission(String permission) {
        if (CspEngine.isStoragePermission(permission) && CspEngine.hasGrantedAllFilesAccess()) {
            return android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return super.checkSelfPermission(permission);
    }

    @Override
    public int checkPermission(String permission, int pid, int uid) {
        if (CspEngine.isStoragePermission(permission) && CspEngine.hasGrantedAllFilesAccess()) {
            return android.content.pm.PackageManager.PERMISSION_GRANTED;
        }
        return super.checkPermission(permission, pid, uid);
    }

    boolean reduced, prepared, playing, foreground;
    int generation;
    int fullscreenPlaybackSession;
    PlaybackController.InlineReturn fullscreenInlineReturn;
    PlaybackController.LivePlayerHandoff pendingLiveHandoff;
    String inlineReturnLeaseId = "";
    String inlineReturnBlurayLeaseId = "";
    final java.util.concurrent.atomic.AtomicLong configImportSeq =
            new java.util.concurrent.atomic.AtomicLong();
    static final int MAX_HOME_SNAPSHOTS = 8;
    final Map<String, SourceEngine> engines =
            Collections.synchronizedMap(new java.util.LinkedHashMap<>(32, 0.75f, true));
    SourceEngine engineAwaitingAccountRefresh;
    final SingleFlight<SourceEngine> engineInitializations = new SingleFlight<>();
    final Map<String, HomeScreen.Snapshot> homeData =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, HomeScreen.Snapshot>(16, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, HomeScreen.Snapshot> eldest) {
                            return size() > MAX_HOME_SNAPSHOTS;
                        }
                    });
    AppDialog appDialog;
    FrameLayout playbackLayer;
    MiniDetails miniDetails;
    boolean miniMode;
    boolean changingMiniEpisode;
    FrameLayout playerOverlay;
    boolean controlsVisible = true;
    boolean playerLocked;
    Runnable hideControls;
    Runnable hideLockButton;
    static final String TOOL_DECLARATION =
            "本产品仅为播放工具，不内置、不提供、不托管任何影视资源或配置地址。请自行合法获取内容与配置，并确保拥有相应使用权。";
    MobileRootShell mobileShell;
    MobileInlinePlayer inlinePlayer;
    MobilePlayerOverlay mobilePlayerOverlay;
    FoldableTabletopController foldableTabletop;
    private android.content.SharedPreferences cachedMobilePrefs;
    private android.content.SharedPreferences cachedSecretsPrefs;
    private int lastUiModeNight = -1;
    int pendingSettingsScrollY = -1;

    android.content.SharedPreferences mobilePrefs() {
        String targetName = privateMode ? "movie_mobile_private" : Prefs.MOBILE_FILE;
        if (cachedMobilePrefs == null) {
            cachedMobilePrefs = getSharedPreferences(targetName, MODE_PRIVATE);
        }
        return cachedMobilePrefs;
    }

    android.content.SharedPreferences secretsPrefs() {
        if (cachedSecretsPrefs == null) {
            cachedSecretsPrefs = getSharedPreferences(Prefs.SECRETS_FILE, MODE_PRIVATE);
        }
        return cachedSecretsPrefs;
    }

    int mobileAccentColor() {
        return Prefs.accentColorForPreset(mobilePrefs().getInt(Prefs.ACCENT_PRESET, 0));
    }

    MobileWindowTracker windowTracker;
    boolean preFullscreenPortrait;
    boolean qaPostureOverrideActive;
    private Intent pendingQaIntent;
    private final MobileWindowTracker.Listener windowTrackerListener =
            this::onWindowSnapshotChanged;

    MobileTheme.Palette mobilePalette() {
        return MobileTheme.of(this);
    }

    private View activeThemeDissolveView;
    private Bitmap activeThemeDissolveBitmap;
    private MotionLoop.Step activeThemeDissolveStep;
    private int themeSwitchSeq;

    private void cancelActiveThemeDissolve() {
        if (activeThemeDissolveStep != null) {
            MotionLoop.remove(activeThemeDissolveStep);
            activeThemeDissolveStep = null;
        }
        if (activeThemeDissolveView != null) {
            if (activeThemeDissolveView.getParent() instanceof ViewGroup) {
                ((ViewGroup) activeThemeDissolveView.getParent())
                        .removeView(activeThemeDissolveView);
            }
            activeThemeDissolveView = null;
        }
        if (activeThemeDissolveBitmap != null) {
            if (!activeThemeDissolveBitmap.isRecycled()) {
                activeThemeDissolveBitmap.recycle();
            }
            activeThemeDissolveBitmap = null;
        }
    }

    private Bitmap captureFastThemeSnapshot(View source) {
        if (source == null || source.getWidth() <= 0 || source.getHeight() <= 0) return null;
        int sw = Math.max(1, source.getWidth() / 2);
        int sh = Math.max(1, source.getHeight() / 2);
        try {
            Bitmap bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.RGB_565);
            Canvas c = new Canvas(bmp);
            c.scale(0.5f, 0.5f);
            source.draw(c);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private ImageView mountThemeDissolveOverlay(final Bitmap snapshot) {
        if (snapshot == null || snapshot.isRecycled()) return null;
        final ViewGroup content = findViewById(android.R.id.content);
        if (content == null) {
            snapshot.recycle();
            return null;
        }
        final ImageView overlay = new ImageView(this);
        overlay.setTag("mobile-theme-dissolve-overlay");
        overlay.setScaleType(ImageView.ScaleType.FIT_XY);
        overlay.setImageBitmap(snapshot);
        overlay.setClickable(false);
        overlay.setFocusable(false);
        overlay.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        UiCompat.setElevation(overlay, dp(64f));
        if (Build.VERSION.SDK_INT >= 21) {
            overlay.setTranslationZ(dp(64f));
        }
        content.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.bringToFront();
        activeThemeDissolveView = overlay;
        activeThemeDissolveBitmap = snapshot;
        return overlay;
    }

    private void animateMountedThemeDissolve(final ImageView overlay) {
        if (overlay == null) return;
        // Wait one layout/draw pass so the newly themed UI + cached posters are 100% ready
        // underneath, then smoothly melt the old-theme snapshot away at locked 120fps.
        final View targetRoot = root != null ? root : overlay;
        targetRoot.post(
                () -> {
                    if (activeThemeDissolveView != overlay || isFinishing()) {
                        return;
                    }
                    final float[] elapsed = {0f};
                    final float durationSec = 0.28f;
                    activeThemeDissolveStep =
                            dt -> {
                                if (activeThemeDissolveView != overlay
                                        || !UiCompat.isAttached(overlay)
                                        || isFinishing()) {
                                    cancelActiveThemeDissolve();
                                    return false;
                                }
                                elapsed[0] += Math.min(0.032f, Math.max(0.004f, dt));
                                float t = Math.min(1f, elapsed[0] / durationSec);
                                // Smooth cubic ease-in-out dissolve with whisper-soft scale drift
                                float ease =
                                        t < 0.5f
                                                ? 4f * t * t * t
                                                : 1f - (float) Math.pow(-2f * t + 2f, 3) * 0.5f;
                                overlay.setAlpha(1f - ease);
                                float sc = 1f + 0.012f * ease;
                                overlay.setScaleX(sc);
                                overlay.setScaleY(sc);
                                if (t >= 1f) {
                                    cancelActiveThemeDissolve();
                                    return false;
                                }
                                return true;
                            };
                    MotionLoop.add(activeThemeDissolveStep);
                });
    }

    private void commitMobileThemeRender() {
        applyMobileSystemBars(false);
        if (current == null) return;
        if (current.home && mobileShell != null) {
            mobileShell.captureStateForThemeSwitch();
            mobileShell.render(true);
        } else if (current.mobileDetail) {
            MobileDetailScreen.relayoutForCurrentPosture(this);
        } else if (inlinePlayer == null) {
            refresh();
        }
    }

    void applyMobileThemeNow() {
        if (isTvDevice() || isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
        for (Screen s : back) {
            s.mobileHome = null;
        }
        boolean inPlayer = current != null && current.player && !miniMode;
        if (!layoutReady || current == null || inPlayer) {
            applyMobileSystemBars(inPlayer);
            return;
        }
        final int seq = ++themeSwitchSeq;
        cancelActiveThemeDissolve();
        boolean animate = !reduced && !MobileMotion.isReduced(this);
        if (!animate) {
            commitMobileThemeRender();
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && getWindow() != null
                && root != null
                && root.getWidth() > 0
                && root.getHeight() > 0) {
            int sw = Math.max(1, root.getWidth() / 2);
            int sh = Math.max(1, root.getHeight() / 2);
            try {
                final Bitmap bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
                final boolean[] settled = {false};
                final Runnable fallback =
                        () -> {
                            if (settled[0] || seq != themeSwitchSeq || isFinishing()) {
                                if (!bmp.isRecycled()) bmp.recycle();
                                return;
                            }
                            settled[0] = true;
                            if (!bmp.isRecycled()) bmp.recycle();
                            commitMobileThemeRender();
                        };
                ui.postDelayed(fallback, 65L);
                android.view.PixelCopy.request(
                        getWindow(),
                        bmp,
                        copyResult -> {
                            ui.removeCallbacks(fallback);
                            if (settled[0]
                                    || seq != themeSwitchSeq
                                    || isFinishing()
                                    || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) {
                                if (!bmp.isRecycled()) bmp.recycle();
                                return;
                            }
                            settled[0] = true;
                            if (copyResult == android.view.PixelCopy.SUCCESS) {
                                // Commit new theme FIRST (setContentView wipes
                                // android.R.id.content),
                                // then immediately mount the old-theme snapshot on top in the same
                                // frame before Choreographer draws so it dissolves at locked
                                // 120fps!
                                commitMobileThemeRender();
                                ImageView overlay = mountThemeDissolveOverlay(bmp);
                                if (overlay != null) {
                                    animateMountedThemeDissolve(overlay);
                                }
                            } else {
                                if (!bmp.isRecycled()) bmp.recycle();
                                commitMobileThemeRender();
                            }
                        },
                        ui);
                return;
            } catch (Throwable ignored) {
            }
        }
        final Bitmap snapshot = captureFastThemeSnapshot(root);
        commitMobileThemeRender();
        ImageView overlay = mountThemeDissolveOverlay(snapshot);
        if (overlay != null) {
            animateMountedThemeDissolve(overlay);
        }
    }

    boolean isReducedTransparency() {
        return prefs != null && prefs.getBoolean(Prefs.REDUCED_TRANSPARENCY, false);
    }

    private static final int PIP_OWNER_NONE = 0;
    private static final int PIP_OWNER_FULLSCREEN = 1;
    private static final int PIP_OWNER_INLINE = 2;
    private static final int PIP_OWNER_FLOATING = 3;
    private static final int PIP_OWNER_LIVE = 4;
    private int activePipOwner = PIP_OWNER_NONE;

    private android.util.Rational resolvePipAspectRatio() {
        int vw = 0;
        int vh = 0;
        try {
            if (current != null && current.player && player != null && prepared) {
                vw = player.getVideoWidth();
                vh = player.getVideoHeight();
            }
        } catch (Throwable ignored) {
        }
        if (vw > 0 && vh > 0) {
            float r = vw / (float) vh;
            // Android enforces PiP aspect ratio within [0.418410, 2.390000].
            if (r >= 0.43f && r <= 2.38f) {
                return new android.util.Rational(vw, vh);
            }
            int clampedW = Math.round(Math.max(0.43f, Math.min(2.38f, r)) * 1000f);
            return new android.util.Rational(clampedW, 1000);
        }
        if (current != null
                && current.mobileDetail
                && inlinePlayer != null
                && inlinePlayer.isActiveForPip()) {
            return inlinePlayer.resolvePipAspectRatio();
        }
        if (MobileFloatingMiniPlayer.isActiveForPip(this)) {
            android.util.Rational miniRatio = MobileFloatingMiniPlayer.activePipAspectRatio(this);
            if (miniRatio != null) {
                return miniRatio;
            }
        }
        if (current != null
                && current.home
                && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE
                && MobileLivePage.isActiveForPip(this)) {
            android.util.Rational liveRatio = MobileLivePage.activePipAspectRatio(this);
            if (liveRatio != null) {
                return liveRatio;
            }
        }
        return new android.util.Rational(16, 9);
    }

    private android.graphics.Rect resolvePipSourceRectHint() {
        try {
            if (current != null
                    && current.player
                    && playbackControls != null
                    && playbackControls.surface != null) {
                View target = playbackControls.surface;
                if (target.getWidth() > 0 && target.getHeight() > 0) {
                    int[] loc = new int[2];
                    target.getLocationOnScreen(loc);
                    return new android.graphics.Rect(
                            loc[0],
                            loc[1],
                            loc[0] + target.getWidth(),
                            loc[1] + target.getHeight());
                }
            }
            if (current != null
                    && current.mobileDetail
                    && inlinePlayer != null
                    && inlinePlayer.isActiveForPip()) {
                return inlinePlayer.getVideoScreenRect();
            }
            if (MobileFloatingMiniPlayer.isActiveForPip(this)) {
                return MobileFloatingMiniPlayer.activeCardScreenRect(this);
            }
            if (current != null
                    && current.home
                    && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE
                    && MobileLivePage.isActiveForPip(this)) {
                return MobileLivePage.activeStageScreenRect(this);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static android.graphics.Rect sanitizePipSourceRectHint(android.graphics.Rect hint) {
        return hint != null && !hint.isEmpty() && hint.left >= 0 && hint.top >= 0 ? hint : null;
    }

    private static android.app.PictureInPictureParams.Builder buildPipParams(
            android.util.Rational ratio, android.graphics.Rect hint, boolean autoEnter) {
        android.app.PictureInPictureParams.Builder b =
                new android.app.PictureInPictureParams.Builder();
        b.setAspectRatio(ratio);
        if (hint != null) {
            b.setSourceRectHint(hint);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setAutoEnterEnabled(autoEnter);
            b.setSeamlessResizeEnabled(true);
        }
        return b;
    }

    boolean enterAppPip() {
        if (android.os.Build.VERSION.SDK_INT < 26) return false;
        try {
            if (current != null && current.player && playerChrome != null) {
                showControls(false);
            }
            android.util.Rational ratio = resolvePipAspectRatio();
            android.graphics.Rect hint = sanitizePipSourceRectHint(resolvePipSourceRectHint());
            boolean autoEnter = Build.VERSION.SDK_INT >= 31 && canAutoPip();
            try {
                return enterPictureInPictureMode(buildPipParams(ratio, hint, autoEnter).build());
            } catch (IllegalArgumentException badHint) {
                if (hint != null) {
                    return enterPictureInPictureMode(
                            buildPipParams(ratio, null, autoEnter).build());
                }
                throw badHint;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    TouchPlayerGesture touchPlayerGesture;
    PlayerChrome playerChrome;
    MoviePlayer player;
    MobileEmbyLibrary.Reporter embyReporter;
    volatile String configOrigin = "";
    volatile boolean destroying;

    boolean isTerminating() {
        return destroying
                || isFinishing()
                || (android.os.Build.VERSION.SDK_INT >= 17 && isDestroyed());
    }

    TextView playStatus, playClock;
    final SeekGesture seekGesture = new SeekGesture();
    String seekStatus = "";
    final Runnable seekPulse =
            new Runnable() {
                public void run() {
                    if (!seekGesture.active) return;
                    if (player == null
                            || !prepared
                            || current == null
                            || !current.player
                            || miniMode
                            || !foreground) {
                        finishSeek(false);
                        return;
                    }
                    seekGesture.advance(SystemClock.uptimeMillis());
                    previewSeek();
                    scheduleHide();
                    ui.postDelayed(this, 100);
                }
            };

    static final class Screen {
        MobileRootShell mobileHome;
        Runnable render;
        String focus, homeReturnFocus;
        int scroll;
        int episodeFocus = -1;
        String episodeFocusLine = "";
        final EpisodeSelection selection = new EpisodeSelection();
        volatile boolean player, home, mobileDetail;
        HomeScreen.State homeState;
        HomeScreen retainedHome;

        /** True while a listing redirect (folder / action / cross-search) has not drawn a page. */
        boolean redirect;

        Screen(Runnable r) {
            render = r;
        }
    }

    /** Foreground activity that source extensions may need for dialogs; cleared on destroy. */
    static volatile MainActivity activeActivity;

    /**
     * Extension background threads must never take the whole app down. Main-thread errors and
     * crashes without extension frames still reach the system handler unchanged.
     */
    static boolean isPluginBackgroundCrash(Thread thread, Throwable error, Thread mainThread) {
        return ListingRoute.isPluginBackgroundCrash(thread, error, mainThread);
    }

    private static volatile boolean crashGuardInstalled;

    static void installPluginCrashGuard() {
        ProxyAddress.ensureLoopbackDirectProxySelector();
        if (crashGuardInstalled) return;
        crashGuardInstalled = true;
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        final Thread main = android.os.Looper.getMainLooper().getThread();
        Thread.setDefaultUncaughtExceptionHandler(
                (thread, error) -> {
                    boolean pluginTrace =
                            ListingRoute.hasPluginFrame(error) || hasDexClassLoaderFrame(error);
                    boolean bgPlugin =
                            isPluginBackgroundCrash(thread, error, main)
                                    || (thread != null
                                            && thread != main
                                            && (pluginTrace
                                                    || thread.getContextClassLoader()
                                                            instanceof
                                                            dalvik.system.DexClassLoader));
                    if (bgPlugin) {
                        AppLog.w(
                                "PluginGuard",
                                "extension thread failed: " + thread.getName(),
                                error);
                        MainActivity activity = activeActivity;
                        if (activity != null)
                            activity.ui.post(
                                    () -> {
                                        if (!activity.isFinishing())
                                            activity.toast("来源扩展出错，已拦截，应用继续运行");
                                    });
                        return;
                    }
                    if (thread == main && pluginTrace) {
                        AppLog.w("PluginGuard", "extension main-thread callback failed", error);
                        MainActivity activity = activeActivity;
                        if (activity != null && activity.prefs != null) {
                            activity.prefs.edit().putString(Prefs.LOADING_SITE, "").commit();
                            activity.ui.post(
                                    () -> {
                                        if (!activity.isFinishing()) activity.toast("扩展操作未能完成，请重试");
                                    });
                        }
                        while (true) {
                            try {
                                android.os.Looper.loop();
                                return;
                            } catch (Throwable nextError) {
                                if (!ListingRoute.hasPluginFrame(nextError)
                                        && !hasDexClassLoaderFrame(nextError)) {
                                    CrashReportStore.recordUncaughtCrash(
                                            activeActivity, thread, nextError);
                                    if (previous != null)
                                        previous.uncaughtException(thread, nextError);
                                    return;
                                }
                                AppLog.w(
                                        "PluginGuard",
                                        "extension main-thread follow-up error",
                                        nextError);
                            }
                        }
                    }
                    AppLog.w(
                            "FatalCrash",
                            "uncaught on " + (thread == null ? "?" : thread.getName()),
                            error);
                    MainActivity activity = activeActivity;
                    CrashReportStore.recordUncaughtCrash(activity, thread, error);
                    if (activity != null && activity.prefs != null) {
                        // Only attribute a fatal uncaught exception to a site when the crashing
                        // thread itself owns an active source load, OR the crash stack originates
                        // in a plugin DEX / source engine call chain. An unrelated UI exception
                        // (e.g. SettingsScreen on the main thread) overlapping a healthy background
                        // HTTP request must NEVER blame that healthy site.
                        String faultSite =
                                attributeUncaughtCrashSite(thread, error, activity.prefs);
                        String staleLoading = activity.prefs.getString(Prefs.LOADING_SITE, "");
                        boolean clearStaleLoading =
                                faultSite.isEmpty()
                                        && staleLoading != null
                                        && !staleLoading.trim().isEmpty();
                        if (!faultSite.isEmpty() || clearStaleLoading) {
                            SharedPreferences.Editor ed =
                                    activity.prefs
                                            .edit()
                                            .putString(
                                                    Prefs.LOADING_SITE,
                                                    clearStaleLoading ? "" : faultSite);
                            if (!faultSite.isEmpty()) {
                                ed.putString(Prefs.CONFIRMED_CRASH_SITE, faultSite);
                            }
                            ed.commit();
                        }
                    }
                    if (previous != null) previous.uncaughtException(thread, error);
                });
    }

    private static final class ActiveSourceLoad {
        final long token;
        final String siteKey;

        ActiveSourceLoad(long token, String siteKey) {
            this.token = token;
            this.siteKey = siteKey;
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<Long, ActiveSourceLoad>
            ACTIVE_SOURCE_LOAD_THREADS = new java.util.concurrent.ConcurrentHashMap<>();

    static void registerActiveSourceLoadThread(Thread thread, long token, String siteKey) {
        if (thread == null) return;
        String clean = siteKey == null ? "" : siteKey.trim();
        if (clean.isEmpty()) {
            ACTIVE_SOURCE_LOAD_THREADS.remove(thread.getId());
        } else {
            ACTIVE_SOURCE_LOAD_THREADS.put(thread.getId(), new ActiveSourceLoad(token, clean));
        }
    }

    static void unregisterActiveSourceLoadThread(Thread thread, long token) {
        if (thread == null) return;
        ActiveSourceLoad cur = ACTIVE_SOURCE_LOAD_THREADS.get(thread.getId());
        if (cur != null && (token <= 0L || cur.token == token)) {
            ACTIVE_SOURCE_LOAD_THREADS.remove(thread.getId(), cur);
        }
    }

    static String activeSourceLoadSiteForThread(Thread thread) {
        if (thread == null) return "";
        ActiveSourceLoad cur = ACTIVE_SOURCE_LOAD_THREADS.get(thread.getId());
        return cur == null ? "" : cur.siteKey;
    }

    private static boolean isSourceEngineClassName(String cls) {
        if (cls == null || cls.isEmpty()) return false;
        if (cls.startsWith("com.github.catvod.")
                || cls.startsWith("com.fongmi.")
                || cls.startsWith("com.whl.quickjs.")
                || cls.startsWith("app.cash.quickjs.")) {
            return true;
        }
        final String pkg = "com.pilipala.marcomovie.";
        if (!cls.startsWith(pkg)) return false;
        String simple = cls.substring(pkg.length());
        int dollar = simple.indexOf('$');
        if (dollar >= 0) simple = simple.substring(0, dollar);
        return "CspEngine".equals(simple)
                || "JsEngine".equals(simple)
                || "WebViewJsEngine".equals(simple)
                || "DrpyEngine".equals(simple)
                || "NativePythonEngine".equals(simple)
                || "HttpT4Engine".equals(simple)
                || "JsonCmsEngine".equals(simple)
                || "CatPawEngine".equals(simple)
                || "AlistEngine".equals(simple)
                || "EmbyEngine".equals(simple)
                || "GuardEngine".equals(simple)
                || "QueuedSourceEngine".equals(simple)
                || "SourceEngine".equals(simple)
                || "QuickJsDeadline".equals(simple)
                || "SpiderGatewayServer".equals(simple)
                || "LocalSourcePackage".equals(simple)
                || "Cms".equals(simple);
    }

    static boolean hasSourceEngineStackFrame(Throwable error) {
        if (error == null) return false;
        int depth = 0;
        for (Throwable t = error; t != null && depth < 12; t = t.getCause(), depth++) {
            for (StackTraceElement e : t.getStackTrace()) {
                if (e != null && isSourceEngineClassName(e.getClassName())) {
                    return true;
                }
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    static String attributeUncaughtCrashSite(
            Thread thread, Throwable error, SharedPreferences prefs) {
        if (prefs == null) return "";
        String threadSite = activeSourceLoadSiteForThread(thread);
        if (!threadSite.isEmpty()) {
            // Authoritative thread-level ownership: this crashing thread belongs strictly to
            // threadSite and must NEVER fall through to blame a newer disk LOADING_SITE or
            // SELECTED_SITE (e.g. healthy B) when a superseded worker A throws late.
            return threadSite;
        }
        String loadingSite = prefs.getString(Prefs.LOADING_SITE, "");
        String cleanLoading = loadingSite == null ? "" : loadingSite.trim();
        String selectedSite = prefs.getString(Prefs.SELECTED_SITE, "");
        String cleanSelected = selectedSite == null ? "" : selectedSite.trim();
        if (ListingRoute.hasPluginFrame(error)
                || hasDexClassLoaderFrame(error)
                || hasSourceEngineStackFrame(error)) {
            return !cleanLoading.isEmpty() ? cleanLoading : cleanSelected;
        }
        return "";
    }

    static boolean hasDexClassLoaderFrame(Throwable error) {
        if (error == null) return false;
        LinkedHashSet<ClassLoader> loaders = new LinkedHashSet<>(CspEngine.LOADERS.values());
        synchronized (CspEngine.ALL_PLUGIN_LOADERS) {
            loaders.addAll(CspEngine.ALL_PLUGIN_LOADERS);
        }
        if (loaders.isEmpty()) return false;
        int depth = 0;
        for (Throwable t = error; t != null && depth < 12; t = t.getCause(), depth++) {
            for (StackTraceElement e : t.getStackTrace()) {
                String cls = e.getClassName();
                if (cls == null
                        || cls.startsWith("android.")
                        || cls.startsWith("java.")
                        || cls.startsWith("javax.")
                        || cls.startsWith("dalvik.")
                        || cls.startsWith("com.android.")
                        || cls.startsWith("com.pilipala.")) continue;
                for (ClassLoader loader : loaders) {
                    try {
                        Class<?> loaded = Class.forName(cls, false, loader);
                        ClassLoader loadedCl = loaded.getClassLoader();
                        if (loadedCl == loader
                                || (loadedCl instanceof dalvik.system.BaseDexClassLoader
                                        && loadedCl != MainActivity.class.getClassLoader())) {
                            return true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    /** Opens a list card without leaving an invisible redirect page in the back stack. */
    void openListing(Cms.Site s, Cms.Video v) {
        if (v == null) return;
        if (s != null
                && (SourceController.isConfigOrNetdiskSite(s)
                        || ConfigCenterBridge.isConfigCenterSite(s))) {
            PluginDialogStyler.allowInteractivePluginUi();
            PluginDialogStyler.watch(this);
        }
        if (v.action != null && !v.action.isEmpty()) {
            sourceAction(s, v.action);
            return;
        }
        if ("action".equalsIgnoreCase(v.tag) && v.id != null && !v.id.isEmpty()) {
            sourceAction(s, v.id);
            return;
        }
        if ("folder".equalsIgnoreCase(v.tag)) {
            open(new Screen(() -> videos(s, v.id, v.title, 1, null)), true);
            return;
        }
        if (v.id != null && v.id.startsWith("msearch:")) {
            crossSearch(Cms.searchTitle(v));
            return;
        }
        if (SourceController.isConfigOrNetdiskActionCard(s, v)) {
            SourceController.sourceAction(this, s, v.id, true);
            return;
        }
        open(new Screen(() -> detail(s, v)), true);
    }

    /**
     * Called by a detail redirect that will not draw its own page. Restores the page underneath so
     * Back never re-runs the redirect forever.
     */
    void dropRedirect() {
        if (current != null && current.redirect && !back.isEmpty()) current = back.pop();
    }

    static boolean isRedirectListing(Cms.Video v) {
        return v != null && ListingRoute.isRedirect(v.tag, v.action, v.id);
    }

    /**
     * Returns true when tapping a list card must execute an action / folder route directly via
     * {@link #openListing(Cms.Site, Cms.Video)} instead of running a Detail poster transition.
     * Unlike {@link #redirectListing(Cms.Site, Cms.Video)}, this never mutates {@code current} or
     * pops the back stack when invoked from Home or a Config Center folder screen.
     */
    boolean shouldBypassDetailTransition(Cms.Site s, Cms.Video v) {
        return v != null
                && (isRedirectListing(v) || SourceController.isConfigOrNetdiskActionCard(s, v));
    }

    /**
     * Detail pages reached for a folder, action or cross-search card hand over to the real page.
     * The invisible detail screen is removed first, so Back returns to the list instead of
     * re-opening the folder in a loop.
     */
    boolean redirectListing(Cms.Site s, Cms.Video v) {
        if (!isRedirectListing(v) && !SourceController.isConfigOrNetdiskActionCard(s, v)) {
            return false;
        }
        if (current != null) current.redirect = true;
        if (back.isEmpty() && "folder".equalsIgnoreCase(v.tag)) {
            open(new Screen(() -> videos(s, v.id, v.title, 1, null)), false);
            return true;
        }
        dropRedirect();
        openListing(s, v);
        return true;
    }

    interface Work<T> {
        T run() throws Exception;
    }

    interface Done<T> {
        void accept(T value) throws Exception;
    }

    static int[] viewportHint;
    boolean layoutReady, layoutIntro;
    int usableWidth, usableHeight;
    int formFactor = TvLayoutPolicy.FORM_PHONE;

    @SuppressWarnings("deprecation")
    static void realDisplayMetrics(Context context, android.util.DisplayMetrics out) {
        if (context == null || out == null) return;
        try {
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            Display display = wm != null ? wm.getDefaultDisplay() : null;
            if (display != null) {
                display.getRealMetrics(out);
            }
        } catch (Throwable ignored) {
        }
        // Fallback must stay on unmodified system metrics: the Activity's own resources may
        // already carry the createConfigurationContext density override from attachBaseContext.
        if (out.widthPixels <= 0 || out.heightPixels <= 0 || out.densityDpi <= 0) {
            try {
                out.setTo(android.content.res.Resources.getSystem().getDisplayMetrics());
            } catch (Throwable ignored) {
            }
        }
        if (out.widthPixels <= 0 || out.heightPixels <= 0 || out.densityDpi <= 0) {
            try {
                out.setTo(context.getResources().getDisplayMetrics());
            } catch (Throwable ignored) {
            }
        }
    }

    static int detectFormFactor(Context base, int widthPixels, int heightPixels, int densityDpi) {
        return TvLayoutPolicy.formFactorForDisplay(widthPixels, heightPixels, densityDpi);
    }

    boolean isTvDevice() {
        return formFactor == TvLayoutPolicy.FORM_TV;
    }

    boolean isPortrait() {
        return TvLayoutPolicy.isPortrait(windowWidth(), windowHeight());
    }

    boolean useBottomDock() {
        return TvLayoutPolicy.useBottomDock(windowWidth(), windowHeight(), formFactor);
    }

    boolean useTopDock() {
        return isTvDevice() && !useLeftDock();
    }

    boolean useLeftDock() {
        return isTvDevice() && prefs.getInt(Prefs.TV_NAVIGATION_MODE, 0) == 1;
    }

    boolean lastMobileForceLightStatusIcons;
    boolean mobileSystemBarsInitialized;
    boolean suppressTransitionContentView;

    void applyMobileSystemBars(boolean fullscreenPlayer) {
        applyMobileSystemBars(fullscreenPlayer, false);
    }

    /**
     * Lightweight scroll-safe status bar icon polarity update. Unlike {@link
     * #applyMobileSystemBars(boolean, boolean)}, this never replaces the window background, never
     * calls {@code setDecorFitsSystemWindows} or {@code controller.show(systemBars())}, and never
     * triggers a DecorView relayout / WindowInsets storm during vertical scroll.
     */
    void updateMobileStatusBarIconPolarity(boolean forceLightStatusIcons) {
        if (isTvDevice()) return;
        if (mobileSystemBarsInitialized
                && lastMobileForceLightStatusIcons == forceLightStatusIcons) {
            return;
        }
        lastMobileForceLightStatusIcons = forceLightStatusIcons;
        try {
            Window w = getWindow();
            if (w == null) return;
            MobileTheme.Palette p = mobilePalette();
            boolean darkStatusIcons = !p.isDark && !forceLightStatusIcons;
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController controller = w.getInsetsController();
                if (controller != null) {
                    int flag =
                            darkStatusIcons
                                    ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    : 0;
                    controller.setSystemBarsAppearance(
                            flag, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                }
            } else if (Build.VERSION.SDK_INT >= 23) {
                View decor = w.getDecorView();
                int cur = decor.getSystemUiVisibility();
                int next =
                        darkStatusIcons
                                ? (cur | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)
                                : (cur & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
                if (next != cur) {
                    decor.setSystemUiVisibility(next);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    void applyMobileSystemBars(boolean fullscreenPlayer, boolean forceLightStatusIcons) {
        if (isTvDevice()) return;
        if (!fullscreenPlayer) {
            lastMobileForceLightStatusIcons = forceLightStatusIcons;
            mobileSystemBarsInitialized = true;
        } else {
            mobileSystemBarsInitialized = false;
        }
        try {
            Window w = getWindow();
            if (w == null) return;
            WindowManager.LayoutParams lp = w.getAttributes();
            try {
                java.lang.reflect.Field f = lp.getClass().getField("layoutInDisplayCutoutMode");
                // 3 == LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS (API 30+), 1 == SHORT_EDGES (API 28+)
                int cutoutMode = Build.VERSION.SDK_INT >= 30 ? 3 : 1;
                if (f.getInt(lp) != cutoutMode) {
                    f.setInt(lp, cutoutMode);
                    w.setAttributes(lp);
                }
            } catch (Throwable ignored) {
            }
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
            }
            if (fullscreenPlayer) {
                w.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
                w.getDecorView().setSystemUiVisibility(5894);
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController controller = w.getInsetsController();
                    if (controller != null) {
                        int mask =
                                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        controller.setSystemBarsAppearance(0, mask);
                        controller.hide(WindowInsets.Type.systemBars());
                        controller.setSystemBarsBehavior(
                                WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    }
                }
            } else {
                MobileTheme.Palette p = mobilePalette();
                boolean lightCanvas = !p.isDark;
                boolean darkStatusIcons = lightCanvas && !forceLightStatusIcons;
                boolean darkNavIcons = lightCanvas;
                w.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
                w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
                w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
                w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                w.setStatusBarColor(Color.TRANSPARENT);
                w.setNavigationBarColor(Color.TRANSPARENT);
                w.setBackgroundDrawable(new ColorDrawable(p.bgCanvas));
                int vis =
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
                if (darkStatusIcons && Build.VERSION.SDK_INT >= 23) {
                    vis |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                if (darkNavIcons && Build.VERSION.SDK_INT >= 26) {
                    vis |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                w.getDecorView().setSystemUiVisibility(vis);
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController controller = w.getInsetsController();
                    if (controller != null) {
                        controller.show(WindowInsets.Type.systemBars());
                        int mask =
                                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        int flags = 0;
                        if (darkStatusIcons) {
                            flags |= WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
                        }
                        if (darkNavIcons) {
                            flags |= WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        }
                        controller.setSystemBarsAppearance(flags, mask);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    int navigationBarHeight() {
        if (isTvDevice()) return 0;
        try {
            Window w = getWindow();
            if (w == null) return 0;
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets insets = w.getDecorView().getRootWindowInsets();
                if (insets != null) {
                    int bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
                    return Math.max(0, Math.min(dp(56), bottom));
                }
            }
            if (root != null) {
                android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
                if (android.os.Build.VERSION.SDK_INT >= 17) {
                    getWindowManager().getDefaultDisplay().getRealMetrics(dm);
                } else {
                    getWindowManager().getDefaultDisplay().getMetrics(dm);
                }
                int[] loc = new int[2];
                root.getLocationOnScreen(loc);
                int rootBottom = loc[1] + root.getHeight();
                if (root.getHeight() > 0 && dm.heightPixels - rootBottom >= dp(24)) {
                    return 0;
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                android.view.WindowInsets insets = w.getDecorView().getRootWindowInsets();
                if (insets != null) {
                    return Math.max(0, Math.min(dp(56), insets.getSystemWindowInsetBottom()));
                }
            }
        } catch (Throwable ignored) {
        }
        return dp(18);
    }

    void togglePlayerOrientation() {
        if (isTvDevice() || playerLocked) return;
        if (isPortrait()) {
            PlaybackController.setShortDramaMode(this, false);
            setRequestedOrientation(
                    android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        } else {
            PlaybackController.setShortDramaMode(this, true);
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        }
        if (playerChrome != null) playerChrome.relayout();
    }

    int windowWidth() {
        if (qaPostureOverrideActive && windowTracker != null) {
            int ow = windowTracker.currentSnapshot().widthPx;
            if (ow > 0) return ow;
        }
        return usableWidth > 0 ? usableWidth : getResources().getDisplayMetrics().widthPixels;
    }

    int windowHeight() {
        if (qaPostureOverrideActive && windowTracker != null) {
            int oh = windowTracker.currentSnapshot().heightPx;
            if (oh > 0) return oh;
        }
        return usableHeight > 0 ? usableHeight : getResources().getDisplayMetrics().heightPixels;
    }

    @Override
    protected void attachBaseContext(Context base) {
        android.util.DisplayMetrics deviceMetrics = new android.util.DisplayMetrics();
        realDisplayMetrics(base, deviceMetrics);
        int detectedForm =
                detectFormFactor(
                        base,
                        deviceMetrics.widthPixels,
                        deviceMetrics.heightPixels,
                        deviceMetrics.densityDpi);
        android.util.DisplayMetrics screen = new android.util.DisplayMetrics();
        ((WindowManager) base.getSystemService(Context.WINDOW_SERVICE))
                .getDefaultDisplay()
                .getMetrics(screen);
        int percent =
                Prefs.clampMobileUiScale(
                        base.getSharedPreferences(Prefs.MOBILE_FILE, 0)
                                .getInt(Prefs.MOBILE_UI_SCALE_PERCENT, 100));
        int[] hint = viewportHint;
        if (hint != null && hint[0] == screen.widthPixels && hint[1] == screen.heightPixels) {
            screen.widthPixels = hint[2];
            screen.heightPixels = hint[3];
        }
        android.content.res.Configuration layout =
                new android.content.res.Configuration(base.getResources().getConfiguration());
        layout.densityDpi =
                TvLayoutPolicy.deviceDensityDpi(
                        screen.widthPixels, screen.heightPixels, percent, detectedForm);
        float density = layout.densityDpi / 160f;
        if (detectedForm == TvLayoutPolicy.FORM_TV) {
            layout.screenWidthDp =
                    Math.round(Math.max(screen.widthPixels, screen.heightPixels) / density);
            layout.screenHeightDp =
                    Math.round(Math.min(screen.widthPixels, screen.heightPixels) / density);
        } else {
            layout.screenWidthDp = Math.round(screen.widthPixels / density);
            layout.screenHeightDp = Math.round(screen.heightPixels / density);
        }
        layout.smallestScreenWidthDp = Math.min(layout.screenWidthDp, layout.screenHeightDp);
        super.attachBaseContext(base.createConfigurationContext(layout));
    }

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        if (getResources() != null && getResources().getConfiguration() != null) {
            lastUiModeNight =
                    getResources().getConfiguration().uiMode
                            & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        }
        privateMode = PrivacySpace.active;
        if (privateMode) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        activeActivity = this;
        installPluginCrashGuard();
        android.util.DisplayMetrics rawScreen = new android.util.DisplayMetrics();
        realDisplayMetrics(this, rawScreen);
        formFactor =
                detectFormFactor(
                        this, rawScreen.widthPixels, rawScreen.heightPixels, rawScreen.densityDpi);
        setRequestedOrientation(
                isTvDevice()
                        ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
        configStore = new ConfigStore(getFilesDir());
        LiveController.initSnapshotDir(this);
        if (isTvDevice()) {
            getWindow().getDecorView().setSystemUiVisibility(5894);
        } else {
            applyMobileSystemBars(false);
        }
        prefs = getSharedPreferences(privateMode ? "movie-private" : Prefs.FILE, MODE_PRIVATE);
        cleanupLegacyPrivateHistory(getSharedPreferences("movie-private", MODE_PRIVATE));
        final int priorBootCrashes = recordStartupBootGuard(getCacheDir());
        final int[] priorExitInfo = queryLastProcessExitInfo();
        final int priorExitReason = priorExitInfo[0];
        final int priorExitStatus = priorExitInfo[1];
        final String pendingLoadingSite = prefs.getString(Prefs.LOADING_SITE, "");
        final String confirmedCrashSite = prefs.getString(Prefs.CONFIRMED_CRASH_SITE, "");
        final String priorCrashSiteKey =
                confirmedCrashSite != null && !confirmedCrashSite.trim().isEmpty()
                        ? confirmedCrashSite.trim()
                        : (pendingLoadingSite != null ? pendingLoadingSite.trim() : "");
        final boolean priorLoadingCrash =
                shouldTreatLoadingSiteAsCrash(
                        pendingLoadingSite, confirmedCrashSite, priorExitReason, priorExitStatus);
        if (!pendingLoadingSite.isEmpty() && !priorLoadingCrash) {
            // Previous process exited cleanly, via OS memory/freezer/SIGKILL reclaim, or on
            // API 23-29 without crash evidence while a slow home request was in flight; clear only
            // the transient loading marker and keep user's selected/preferred site intact.
            prefs.edit().putString(Prefs.LOADING_SITE, "").apply();
        }
        boolean bootResetSelected = false;
        if (priorBootCrashes >= 1 || priorLoadingCrash) {
            purgeVolatileCrashCaches(getCacheDir());
            if (priorBootCrashes >= 2 && priorLoadingCrash) {
                String beforeBootSel = prefs.getString(Prefs.SELECTED_SITE, "");
                clearRecoveredCrashSite(prefs);
                String afterBootSel = prefs.getString(Prefs.SELECTED_SITE, "");
                bootResetSelected =
                        beforeBootSel != null
                                && !beforeBootSel.isEmpty()
                                && (afterBootSel == null || afterBootSel.isEmpty());
            }
        }
        final boolean bootGuardResetSite = bootResetSelected;
        if (isTvDevice() && !prefs.getBoolean("tv_top_nav_default_v1", false)) {
            prefs.edit()
                    .putInt(Prefs.TV_NAVIGATION_MODE, 0)
                    .putInt(Prefs.TV_DOCK_POSITION, 1)
                    .putBoolean("tv_top_nav_default_v1", true)
                    .apply();
        }
        if (privateMode) {
            WatchHistory.historyCorrupted = false;
        } else {
            WatchHistory.historyCorrupted = prefs.getBoolean(WatchHistory.CORRUPTED_PREF, false);
            if (WatchHistory.historyCorrupted) {
                ui.post(() -> toast("检测到观看历史数据损坏，已自动备份至本地。为保护数据，已暂停历史更新与云端覆盖。"));
            }
        }
        reduced = prefs.getBoolean(Prefs.REDUCED, false);
        configOrigin = prefs.getString("origin", "");
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                int memClass = am.getMemoryClass();
                images.resize(ImageDecodePolicy.cacheBytes(memClass));
                ImmersivePoster.applyMemoryBudget(memClass);
                MobileHeroArtworkResolver.applyMemoryBudget(memClass);
            }
        } catch (Exception ignored) {
        }
        if (!isTvDevice()) {
            windowTracker = new MobileWindowTracker(this);
            windowTracker.addListener(windowTrackerListener);
            Intent launchIntent = getIntent();
            if (launchIntent != null && launchIntent.hasExtra("qa_mode")) {
                pendingQaIntent = launchIntent;
            }
        }
        try {
            String prefOrigin =
                    prefs.contains(Prefs.ORIGIN) ? prefs.getString(Prefs.ORIGIN, null) : null;
            String prefSelected =
                    prefs.contains(Prefs.SELECTED_SITE)
                            ? prefs.getString(Prefs.SELECTED_SITE, null)
                            : null;
            String prefSubId =
                    prefs.contains(Prefs.ACTIVE_SUBSCRIPTION_ID)
                            ? prefs.getString(Prefs.ACTIVE_SUBSCRIPTION_ID, null)
                            : null;
            ConfigStore.RecoveredState recovered =
                    configStore.loadRecoveredState(prefOrigin, prefSelected, prefSubId);
            if (recovered != null && recovered.raw != null && !recovered.raw.isEmpty()) {
                configOrigin = recovered.origin == null ? "" : recovered.origin;
                // Keep crash-recovery decisions intact across snapshot healing: once a confirmed
                // faulty site has been cleared on boot, never let config-state.json re-select that
                // same faulty site back into Prefs.SELECTED_SITE.
                String recoveredSkip = prefs.getString(Prefs.RECOVERED_SKIP_SITE, "");
                String cleanRecoveredSkip = recoveredSkip == null ? "" : recoveredSkip.trim();
                boolean suppressCrashedSelectedHeal =
                        bootGuardResetSite
                                || (priorLoadingCrash
                                        && !priorCrashSiteKey.isEmpty()
                                        && priorCrashSiteKey.equals(recovered.selectedSite))
                                || (!cleanRecoveredSkip.isEmpty()
                                        && cleanRecoveredSkip.equals(recovered.selectedSite));
                boolean needHealOrigin =
                        recovered.fromAtomicBundle && !Objects.equals(recovered.origin, prefOrigin);
                boolean needHealSelected =
                        recovered.fromAtomicBundle
                                && !suppressCrashedSelectedHeal
                                && !Objects.equals(recovered.selectedSite, prefSelected);
                boolean needHealSubId =
                        recovered.subscriptionId != null
                                && !recovered.subscriptionId.isEmpty()
                                && !Objects.equals(recovered.subscriptionId, prefSubId);
                if (needHealOrigin || needHealSelected || needHealSubId) {
                    SharedPreferences.Editor heal = prefs.edit();
                    if (needHealOrigin) {
                        if (recovered.origin != null) {
                            heal.putString(Prefs.ORIGIN, recovered.origin);
                        } else {
                            heal.remove(Prefs.ORIGIN);
                        }
                    }
                    if (needHealSelected) {
                        if (recovered.selectedSite != null) {
                            heal.putString(Prefs.SELECTED_SITE, recovered.selectedSite);
                        } else {
                            heal.remove(Prefs.SELECTED_SITE);
                        }
                    }
                    if (needHealSubId) {
                        heal.putString(Prefs.ACTIVE_SUBSCRIPTION_ID, recovered.subscriptionId);
                    }
                    heal.apply();
                }
                config = Cms.parseConfig(recovered.raw, configOrigin);
                EmbyEngine.reattachSavedLibraries(this, config);
                SourcePicker.applyEdits(this, config, configOrigin);
                if (priorBootCrashes == 0 && !priorLoadingCrash) {
                    SourcePreferences.restoreDefault(this);
                }
            }
        } catch (Exception e) {
            AppLog.w("MainActivity", "load saved config failed", e);
            config = null;
        }
        if (config == null
                && (!MobileEmbyAccounts.listSaved(this).isEmpty()
                        || !AlistAccounts.list(this).isEmpty())) {
            config = new Cms.Config();
            EmbyEngine.reattachSavedLibraries(this, config);
        }
        // Phone / tablet only: restore the offline download queue (never started on TV).
        if (!isTvDevice()) {
            DownloadManager.get(this).setPrivateSpaceActive(privateMode);
            MobileDownloadNotifier.install(this);
            if (!privateMode && prefs != null) {
                final String warmSiteKey = prefs.getString(Prefs.SELECTED_SITE, "");
                if (warmSiteKey != null && !warmSiteKey.isEmpty()) {
                    worker.execute(() -> HomeScreen.prewarmDiskSnapshot(this, warmSiteKey));
                }
            }
        }
        initializePhonetic();
        layoutIntro = b == null || b.getBoolean("layout_initial_launch", false);
        root = newGlassBackdropRoot();
        root.setBackgroundColor(isTvDevice() ? DARK : mobilePalette().bgCanvas);
        setContentView(root);
        root.addOnLayoutChangeListener(
                new View.OnLayoutChangeListener() {
                    public void onLayoutChange(
                            View view,
                            int l,
                            int t,
                            int r,
                            int bottom,
                            int ol,
                            int ot,
                            int or,
                            int ob) {
                        int width = r - l, height = bottom - t;
                        if (width <= 0 || height <= 0) return;
                        view.removeOnLayoutChangeListener(this);
                        usableWidth = width;
                        usableHeight = height;
                        int expected =
                                TvLayoutPolicy.deviceDensityDpi(
                                        width,
                                        height,
                                        Prefs.clampMobileUiScale(
                                                mobilePrefs()
                                                        .getInt(
                                                                Prefs.MOBILE_UI_SCALE_PERCENT,
                                                                100)),
                                        formFactor);
                        if (viewportHint == null
                                && expected != getResources().getDisplayMetrics().densityDpi) {
                            android.util.DisplayMetrics display = new android.util.DisplayMetrics();
                            getWindowManager().getDefaultDisplay().getMetrics(display);
                            viewportHint =
                                    new int[] {
                                        display.widthPixels, display.heightPixels, width, height
                                    };
                            recreate();
                            return;
                        }
                        ui.post(
                                () -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    final String confirmedCrashed =
                                            prefs.getString(Prefs.CONFIRMED_CRASH_SITE, "");
                                    final String crashedSite =
                                            confirmedCrashed != null && !confirmedCrashed.isEmpty()
                                                    ? confirmedCrashed
                                                    : prefs.getString(Prefs.LOADING_SITE, "");
                                    boolean recoveredFromCrash =
                                            priorLoadingCrash
                                                    && crashedSite != null
                                                    && !crashedSite.isEmpty();
                                    boolean resetSelectedOnCrash = false;
                                    if (recoveredFromCrash) {
                                        String beforeSelected =
                                                prefs.getString(Prefs.SELECTED_SITE, "");
                                        clearRecoveredCrashSite(prefs);
                                        String afterSelected =
                                                prefs.getString(Prefs.SELECTED_SITE, "");
                                        resetSelectedOnCrash =
                                                beforeSelected != null
                                                        && !beforeSelected.isEmpty()
                                                        && (afterSelected == null
                                                                || afterSelected.isEmpty());
                                    }
                                    worker.execute(
                                            () ->
                                                    MagnetStream.cleanStaleSessions(
                                                            MainActivity.this));
                                    if (!reduced
                                            && !recoveredFromCrash
                                            && priorBootCrashes == 0
                                            && config != null) {
                                        final String savedKey =
                                                prefs.getString(Prefs.SELECTED_SITE, "");
                                        if (savedKey != null && !savedKey.isEmpty()) {
                                            for (final Cms.Site s : config.sites) {
                                                if (s != null
                                                        && savedKey.equals(s.key)
                                                        && available(s)
                                                        && shouldPrewarmSiteOnStartup(s)) {
                                                    worker.execute(
                                                            () -> {
                                                                try {
                                                                    engine(s);
                                                                } catch (Throwable ignored) {
                                                                }
                                                            });
                                                    break;
                                                }
                                            }
                                        }
                                    }
                                    open(new Screen(() -> home()), false);
                                    layoutReady = true;
                                    final Intent qaPending = pendingQaIntent;
                                    pendingQaIntent = null;
                                    if (qaPending != null) {
                                        ui.post(() -> handleQaHookIntent(qaPending));
                                    } else {
                                        Intent bootIntent = getIntent();
                                        if (bootIntent != null
                                                && bootIntent.getBooleanExtra(
                                                        "open_downloads", false)) {
                                            bootIntent.removeExtra("open_downloads");
                                            ui.post(MainActivity.this::navigateToOfflineDownloads);
                                        }
                                    }
                                    ui.postDelayed(
                                            () -> clearStartupBootGuard(getCacheDir()), 3500);
                                    if (!privateMode && qaPending == null) {
                                        CloudSyncDialog.pullOnStartup(MainActivity.this);
                                        CrashReportDialog.maybePromptOnStartup(MainActivity.this);
                                        if (priorBootCrashes < 2) {
                                            ui.postDelayed(
                                                    () ->
                                                            SourceController
                                                                    .runDailyAutoUpdateIfNeeded(
                                                                            MainActivity.this,
                                                                            false),
                                                    3800);
                                        }
                                    }
                                    if (qaPending != null) {
                                        // Suppress startup modals while automated QA harness runs
                                    } else if ((recoveredFromCrash && resetSelectedOnCrash)
                                            || bootGuardResetSite) {
                                        toast("上次加载该片源时异常退出，已自动重置片源选择");
                                    } else if (priorBootCrashes >= 2) {
                                        toast("检测到连续异常退出，已自动清理临时缓存");
                                    } else if (priorBootCrashes == 1) {
                                        toast("检测到上次异常退出，已自动清理临时缓存");
                                    } else if (!privateMode
                                            && MobileAuthorNotice.shouldShowFirstLaunch(
                                                    MainActivity.this)) {
                                        MobileAuthorNotice.maybeShowFirstLaunch(
                                                MainActivity.this,
                                                () -> {
                                                    if (!privateMode
                                                            && OnboardingScreen.shouldShow(
                                                                    MainActivity.this)) {
                                                        showOnboarding(false);
                                                    } else if (layoutIntro && isTvDevice()) {
                                                        StartupIntro.show(MainActivity.this);
                                                    }
                                                });
                                    } else if (!privateMode
                                            && OnboardingScreen.shouldShow(MainActivity.this)) {
                                        showOnboarding(false);
                                    } else if (layoutIntro && isTvDevice()) {
                                        StartupIntro.show(MainActivity.this);
                                    }
                                });
                    }
                });
    }

    private long lastSystemPipExitUptimeMs = -10_000L;
    private long lastLauncherKeepFloatingUptimeMs = -10_000L;
    private int prePipRootW;
    private int prePipRootH;
    private boolean pendingShrinkOnPipExit;
    private boolean pendingOpenDownloadsOnPipExit;
    private boolean pendingKeepFloatingOnPipExit;
    private boolean pendingExpandFloatingOnPipResume;
    private boolean resumed;

    static boolean shouldShrinkFullscreenOnReentry(
            boolean onFullscreenPlayer,
            boolean openDownloadsExtra,
            boolean isLauncherMainIntent,
            boolean inPipNow,
            long msSincePipExit) {
        if (!onFullscreenPlayer) return false;
        if (openDownloadsExtra) return true;
        if (!isLauncherMainIntent) return false;
        return inPipNow || (msSincePipExit >= 0L && msSincePipExit <= 2500L);
    }

    void navigateToOfflineDownloads() {
        if (isTvDevice() || isFinishing()) return;
        if ((current != null && current.player) || inlinePlayer != null) {
            PlaybackController.shrinkToFloatingMiniPlayer(this);
        }
        if (current != null && current.player) {
            clearPlaybackLoading();
            cancelPageRequests();
            stopWeb();
            stopMagnet();
            releasePlayer();
            applyMobileSystemBars(false);
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
        }
        MobileRootShell.openTab(this, MobileRootShell.TAB_LIBRARY);
        ui.post(() -> MobileDownloads.showSheet(this));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.hasExtra("qa_mode") && !isTvDevice()) {
            if (layoutReady) {
                ui.post(() -> handleQaHookIntent(intent));
            } else {
                pendingQaIntent = intent;
            }
            return;
        }
        if (intent == null || isTvDevice()) return;
        final boolean openDownloads = intent.getBooleanExtra("open_downloads", false);
        if (openDownloads) {
            intent.removeExtra("open_downloads");
        }
        boolean isLauncherMain =
                Intent.ACTION_MAIN.equals(intent.getAction())
                        && intent.hasCategory(Intent.CATEGORY_LAUNCHER);
        boolean inPipNow = isInPipModeSafe();
        long sincePipExit = SystemClock.uptimeMillis() - lastSystemPipExitUptimeMs;
        boolean onFullscreen = current != null && current.player;
        if (shouldShrinkFullscreenOnReentry(
                onFullscreen, openDownloads, isLauncherMain, inPipNow, sincePipExit)) {
            if (inPipNow) {
                pendingShrinkOnPipExit = true;
                pendingOpenDownloadsOnPipExit |= openDownloads;
            } else {
                ui.post(
                        () -> {
                            if (isFinishing()) return;
                            if (openDownloads) {
                                navigateToOfflineDownloads();
                            } else {
                                PlaybackController.shrinkToFloatingMiniPlayer(MainActivity.this);
                            }
                        });
            }
        } else if (openDownloads) {
            if (inPipNow) {
                pendingShrinkOnPipExit = true;
                pendingOpenDownloadsOnPipExit = true;
                pendingKeepFloatingOnPipExit = true;
                lastLauncherKeepFloatingUptimeMs = SystemClock.uptimeMillis();
                pendingExpandFloatingOnPipResume = false;
            } else if (layoutReady) {
                ui.post(this::navigateToOfflineDownloads);
            }
        } else if (isLauncherMain
                && MobileFloatingMiniPlayer.isActive(this)
                && (inPipNow || (sincePipExit >= 0L && sincePipExit <= 2500L))) {
            pendingKeepFloatingOnPipExit = true;
            lastLauncherKeepFloatingUptimeMs = SystemClock.uptimeMillis();
            pendingExpandFloatingOnPipResume = false;
        }
    }

    private void onWindowSnapshotChanged(MobileWindowState.WindowSnapshot snapshot) {
        if (isFinishing()
                || (Build.VERSION.SDK_INT >= 17 && isDestroyed())
                || isInPipModeSafe()
                || !layoutReady
                || isTvDevice()
                || current == null) {
            return;
        }
        if (current.player) {
            if (playerChrome != null) playerChrome.relayout();
            return;
        }
        if (current.mobileDetail) {
            MobileDetailScreen.relayoutForCurrentPosture(this);
        } else if (current.home && mobileShell != null) {
            mobileShell.onPostureSnapshotChanged(snapshot);
        }
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (isInPipModeSafe()) {
            return;
        }
        boolean uiModeChanged = false;
        if (newConfig != null) {
            int nextNight = newConfig.uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            if (lastUiModeNight != -1 && nextNight != lastUiModeNight) {
                uiModeChanged = true;
            }
            lastUiModeNight = nextNight;
        }
        if (!layoutReady || root == null) return;
        if (windowTracker != null && !qaPostureOverrideActive) {
            windowTracker.refreshNow();
        }
        boolean refreshedForOrientation = false;
        if (!isTvDevice()
                && !qaPostureOverrideActive
                && usableWidth > 0
                && usableHeight > 0
                && newConfig != null) {
            boolean configPortrait =
                    newConfig.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT;
            boolean configLandscape =
                    newConfig.orientation
                            == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
            if ((configPortrait && usableWidth > usableHeight)
                    || (configLandscape && usableWidth < usableHeight)) {
                int tmp = usableWidth;
                usableWidth = usableHeight;
                usableHeight = tmp;
                if (current != null && current.player) {
                    if (playerChrome != null) playerChrome.scheduleLayout();
                } else if (current != null && current.mobileDetail) {
                    MobileDetailScreen.relayoutForCurrentPosture(this);
                    refreshedForOrientation = true;
                } else if (current != null && current.home && mobileShell != null) {
                    MobileHomePage.captureHeroStateForRelayout();
                    mobileShell.onPostureSnapshotChanged(
                            windowTracker != null ? windowTracker.currentSnapshot() : null);
                    refreshedForOrientation = true;
                } else if (current != null && inlinePlayer == null) {
                    refresh();
                    refreshedForOrientation = true;
                }
            }
        }
        if (uiModeChanged
                && !isTvDevice()
                && mobilePrefs().getInt(Prefs.THEME_MODE, MobileTheme.MODE_SYSTEM)
                        == MobileTheme.MODE_SYSTEM) {
            if (refreshedForOrientation) {
                for (Screen s : back) s.mobileHome = null;
                applyMobileSystemBars(current != null && current.player && !miniMode);
            } else {
                applyMobileThemeNow();
            }
        }
        root.post(this::syncRootDimensions);
        ui.postDelayed(this::syncRootDimensions, 140);
    }

    boolean isStalePostPipBounds(int w, int h) {
        long sinceExit = SystemClock.uptimeMillis() - lastSystemPipExitUptimeMs;
        if (sinceExit < 0L || sinceExit >= 400L) return false;
        if (prePipRootW <= 0 || prePipRootH <= 0) return false;
        return Math.max(w, h) < Math.round(Math.max(prePipRootW, prePipRootH) * 0.75f);
    }

    void syncRootDimensions() {
        if (isFinishing()
                || isDestroyed()
                || !foreground
                || isInPipModeSafe()
                || root == null
                || !layoutReady) return;
        if (qaPostureOverrideActive) return;
        int w = root.getWidth(), h = root.getHeight();
        if (w <= 0 || h <= 0) return;
        if (isStalePostPipBounds(w, h)) return;
        int prevW = usableWidth;
        boolean orientationFlipped = (w < h) != (usableWidth < usableHeight);
        boolean majorWidthShift = prevW > 0 && Math.abs(w - prevW) >= dp(48);
        boolean dimsChanged = (w != usableWidth || h != usableHeight);
        if (dimsChanged) {
            usableWidth = w;
            usableHeight = h;
        }
        if (windowTracker != null) {
            windowTracker.refreshNow();
        }
        if (dimsChanged) {
            if (current != null && current.player) {
                if (playerChrome != null) playerChrome.relayout();
                if (playbackControls != null)
                    playbackControls.resize(
                            playbackControls.videoWidth, playbackControls.videoHeight);
            } else if (current != null && current.mobileDetail) {
                MobileDetailScreen.relayoutForCurrentPosture(this);
            } else if (current != null && current.home && mobileShell != null) {
                MobileHomePage.captureHeroStateForRelayout();
                mobileShell.onPostureSnapshotChanged(
                        windowTracker != null ? windowTracker.currentSnapshot() : null);
            } else if (current != null
                    && (orientationFlipped || majorWidthShift)
                    && inlinePlayer == null
                    && !MobileHistoryGalleryPage.TAG_PAGE_ROOT.equals(root.getTag())
                    && !"curated-wall-root".equals(root.getTag())) {
                refresh();
            }
        } else if (current != null && current.home && mobileShell != null) {
            // Reconcile pre-swapped usableWidth/usableHeight with newly settled WindowSnapshot
            mobileShell.onPostureSnapshotChanged(
                    windowTracker != null ? windowTracker.currentSnapshot() : null);
        }
        if (current != null
                && (current.player
                        || current.mobileDetail
                        || (current.home
                                && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE))) {
            syncAutoPip();
        }
    }

    void watchRootLayout(FrameLayout targetRoot) {
        if (targetRoot == null) return;
        targetRoot.addOnLayoutChangeListener(
                (view, l, t, r, b, ol, ot, or, ob) -> {
                    int w = r - l, h = b - t;
                    if (w <= 0 || h <= 0 || !layoutReady || view != root) return;
                    if (w != usableWidth || h != usableHeight) {
                        ui.post(this::syncRootDimensions);
                    }
                });
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        out.putBoolean("layout_initial_launch", !layoutReady && layoutIntro);
        super.onSaveInstanceState(out);
    }

    int dp(float x) {
        return Math.round(x * getResources().getDisplayMetrics().density);
    }

    void glass(View view, float radius) {
        com.pilipala.glass.GlassworkSurface.attach(
                view,
                root,
                dp(radius),
                () ->
                        glassFreezeController.shouldReduceTransparency(
                                prefs.getBoolean(Prefs.REDUCED_TRANSPARENCY, false)));
    }

    GradientDrawable bg(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    TextView text(String s, float size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(size);
        t.setFontFeatureSettings("kern");
        return t;
    }

    LinearLayout vertical() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    LinearLayout row() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    void gap(LinearLayout p, int n) {
        View v = new View(this);
        p.addView(v, new LinearLayout.LayoutParams(1, dp(n)));
    }

    void paragraph(String s) {
        TextView t = text(s, 16, !isTvDevice() ? mobilePalette().textSecondary : MUTED);
        t.setLineSpacing(dp(5), 1);
        body.addView(t);
        gap(body, 14);
    }

    Button button(String label, String key, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setTextColor(WHITE);
        b.setAllCaps(false);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setStateListAnimator(null);
        b.setOutlineProvider(null);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(20), dp(9), dp(20), dp(9));
        b.setBackground(bg(0xff242429, 12));
        b.setTag(key);
        UiCompat.setDefaultFocusHighlightEnabled(b, false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(isTvDevice());
        b.setOnClickListener(v -> action.run());
        pressFeedback(b);
        b.setOnFocusChangeListener(
                (v, f) ->
                        FocusMotion.style(
                                this, b, f, 0xff242429, WHITE, 12, WHITE, DARK, false, 1.025f));
        return b;
    }

    void pressFeedback(View view) {
        if (!isTvDevice()) {
            MobileMotion.bindPress(view, 0.94f);
            return;
        }
        view.setOnTouchListener(
                (v, event) -> {
                    if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                        v.requestFocus();
                        FocusMotion.press(this, v, true);
                    } else if (event.getAction() == android.view.MotionEvent.ACTION_UP
                            || event.getAction() == android.view.MotionEvent.ACTION_CANCEL)
                        FocusMotion.press(this, v, false);
                    return false;
                });
        view.setOnKeyListener(
                (v, key, event) -> {
                    FocusMotion.key(this, v, key, event);
                    return false;
                });
    }

    Button navButton(String label, String key, Runnable action) {
        Button b = button(label, key, action);
        b.setTextSize(13.5f);
        b.setSingleLine(true);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(14), dp(6), dp(14), dp(6));
        b.setMinHeight(dp(38));
        b.setMinimumHeight(dp(38));
        GradientDrawable pill = bg(0xff282832, 19);
        pill.setStroke(Math.max(1, dp(1)), 0x26ffffff);
        b.setBackground(pill);
        b.setTextColor(0xffe6e6ee);
        b.setOnFocusChangeListener(
                (v, f) ->
                        FocusMotion.style(
                                this, b, f, 0xff282832, WHITE, 19, 0xffe6e6ee, DARK, false, 1.02f));
        return b;
    }

    void chooseOrImport() {
        if (config == null) importDialog();
        else chooseSources();
    }

    void addButton(LinearLayout p, Button b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.setMargins(dp(4), dp(5), dp(10), dp(8));
        p.addView(b, lp);
    }

    int statusBarHeight() {
        int best = isTvDevice() ? 0 : dp(34);
        try {
            if (getWindow() != null && getWindow().getDecorView() != null) {
                WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
                if (insets != null) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        best =
                                Math.max(
                                        best,
                                        insets.getInsets(
                                                        WindowInsets.Type.statusBars()
                                                                | WindowInsets.Type.displayCutout())
                                                .top);
                    } else {
                        best = Math.max(best, insets.getSystemWindowInsetTop());
                        if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                            best = Math.max(best, insets.getDisplayCutout().getSafeInsetTop());
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            int resId =
                    android.content.res.Resources.getSystem()
                            .getIdentifier("status_bar_height", "dimen", "android");
            if (resId > 0) {
                best =
                        Math.max(
                                best,
                                android.content.res.Resources.getSystem()
                                        .getDimensionPixelSize(resId));
            }
        } catch (Exception ignored) {
        }
        try {
            int resId = getResources().getIdentifier("status_bar_height", "dimen", "android");
            if (resId > 0) {
                best = Math.max(best, getResources().getDimensionPixelSize(resId));
            }
        } catch (Exception ignored) {
        }
        return best;
    }

    void renderPage(String title, String eyebrow) {
        renderPage(title, eyebrow, false);
    }

    void preparePage(boolean navigation) {
        cancelActiveTransition();
        dismissOnboarding();
        clearPlaybackLoading();
        cancelArtwork();
        cancelPageRequests();
        PluginDialogStyler.clearInteractivePluginUiLeaseIfNoVisibleDialog(this);
        if (current != null) current.home = navigation;
        if (searchScreen != null) {
            searchScreen.close();
            searchScreen = null;
        }
        updateScreen = null;
        stopWeb();
        stopMagnet();
        releasePlayer();
        if (!isTvDevice()) {
            applyMobileSystemBars(false);
        }
        generation++;
    }

    void renderPage(String title, String eyebrow, boolean navigation) {
        preparePage(navigation);
        root = newGlassBackdropRoot();
        root.setClipChildren(false);
        root.setClipToPadding(false);
        root.setBackgroundColor(isTvDevice() ? 0xff0d0f14 : mobilePalette().bgCanvas);
        int tvBgMode = HomeAmbient.effectiveBgMode(this);
        if (!isTvDevice() || tvBgMode == Prefs.BG_MODE_WALLPAPER) {
            root.addView(ImageLoader.createAtmosphere(this), new FrameLayout.LayoutParams(-1, -1));
        }
        homeAmbient = null;
        boolean wantAmbient =
                isTvDevice()
                        ? (tvBgMode == Prefs.BG_MODE_ADAPTIVE || tvBgMode == Prefs.BG_MODE_GRADIENT)
                        : (navigation
                                && prefs.getBoolean(Prefs.HOME_AMBIENT, true)
                                && !prefs.getBoolean(Prefs.WALLPAPER_ENABLED, false));
        if (wantAmbient) {
            homeAmbient = new HomeAmbient(this);
            root.addView(homeAmbient, new FrameLayout.LayoutParams(-1, -1));
        }
        if (!isTvDevice() && navigation)
            root.addView(homeGradient(), new FrameLayout.LayoutParams(-1, -1));
        scroll = new TvScrollView(this);
        scroll.setClipChildren(false);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(true);
        body = vertical();
        body.setClipChildren(false);
        body.setClipToPadding(false);
        if (!isTvDevice()) {
            int sidePad = isPortrait() ? dp(18) : dp(28);
            body.setPadding(sidePad, statusBarHeight() + dp(16), sidePad, dp(48));
        } else {
            body.setPadding(dp(46), dp(26), dp(46), dp(44));
        }
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        watchRootLayout(root);
        homeDock = null;
        if (navigation) {
            homeDock = new HomeDock(this);
            if (useBottomDock()) {
                body.setPadding(dp(18), statusBarHeight() + dp(14), dp(18), dp(86));
            } else if (homeDock.tvTopLabeled) {
                body.setPadding(
                        homeDock.leftSafeInsetPx(),
                        homeDock.topSafeInsetPx(),
                        homeDock.rightSafeInsetPx(),
                        dp(36));
            } else if (useTopDock()) {
                body.setPadding(dp(34), dp(18), dp(34), dp(36));
            } else if (useLeftDock()) {
                body.setPadding(
                        homeDock.leftSafeInsetPx(), dp(18), homeDock.rightSafeInsetPx(), dp(36));
            } else {
                body.setPadding(dp(34), dp(18), dp(34), dp(36));
            }
            if (!homeDock.tvLeft && !homeDock.tvTopLabeled) {
                LinearLayout brandRow = row();
                brandRow.setTag("home-brand");
                brandRow.setGravity(Gravity.CENTER_VERTICAL);
                ImageView brandMark = new ImageView(this);
                brandMark.setImageResource(R.drawable.logo_mark);
                LinearLayout.LayoutParams brandSize = new LinearLayout.LayoutParams(dp(30), dp(30));
                brandSize.rightMargin = dp(10);
                brandRow.addView(brandMark, brandSize);
                TextView brand = text("MARCO MOVIE", 14, WHITE);
                brand.setIncludeFontPadding(false);
                brand.setSingleLine(true);
                brand.setLetterSpacing(.10f);
                brand.setTypeface(null, Typeface.BOLD);
                brandRow.addView(brand);
                if (homeDock.topMode) {
                    int dockLeftPx = Math.max(0, (windowWidth() - dp(homeDock.mainDp)) / 2);
                    int maxBrandWidth = dockLeftPx - dp(34 + 14);
                    if (maxBrandWidth < dp(90)) {
                        brand.setVisibility(View.GONE);
                    } else {
                        brand.setMaxWidth(Math.max(dp(50), maxBrandWidth - dp(40)));
                        brand.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    }
                    FrameLayout.LayoutParams brandLayout =
                            new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    dp(homeDock.crossDp),
                                    Gravity.LEFT | Gravity.TOP);
                    brandLayout.leftMargin = dp(34);
                    brandLayout.topMargin = dp(16);
                    root.addView(brandRow, brandLayout);
                    if (!title.isEmpty()) gap(body, 14);
                } else {
                    body.addView(brandRow);
                    gap(body, title.isEmpty() ? 14 : 22);
                }
            }
        }
        if (!title.isEmpty()) {
            int eyeColor = !isTvDevice() ? mobilePalette().accent : 0xffa9c9f3;
            int headingColor = !isTvDevice() ? mobilePalette().textPrimary : WHITE;
            TextView eye = text(eyebrow, 12, eyeColor);
            eye.setLetterSpacing(.15f);
            body.addView(eye);
            gap(body, 10);
            TextView heading = text(title, 36, headingColor);
            heading.setTypeface(null, Typeface.BOLD);
            body.addView(heading);
            gap(body, 16);
        }
        if (!MobileMotion.isReduced(this)) {
            body.setTranslationY(dp(4));
            body.animate()
                    .translationY(0)
                    .setDuration(MotionTokens.DURATION_FAST_MS)
                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                    .start();
        }
    }

    /**
     * Soft home backdrop: a cool light from the top, deepening toward the bottom, with gentle side
     * shading. Sits above the poster colors or wallpaper and below all content.
     */
    View homeGradient() {
        boolean glowActive = homeAmbient != null && homeAmbient.getVisibility() == View.VISIBLE;
        GradientDrawable vertical =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        glowActive
                                ? new int[] {
                                    0x10000000, 0x00000000, 0x08060910, 0x22060910, 0x48060910
                                }
                                : new int[] {
                                    0x1c000000, 0x00000000, 0x18080a0f, 0x66080a0f, 0xb8080a0f
                                });
        GradientDrawable sides =
                new GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        glowActive
                                ? new int[] {0x22000000, 0x00000000, 0x00000000, 0x14000000}
                                : new int[] {0x38000000, 0x00000000, 0x00000000, 0x26000000});
        View scrim = new View(this);
        scrim.setTag("home-gradient");
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        scrim.setBackground(
                new android.graphics.drawable.LayerDrawable(
                        new android.graphics.drawable.Drawable[] {vertical, sides}));
        return scrim;
    }

    boolean available(Cms.Site s) {
        return SourceController.available(this, s);
    }

    volatile int engineEpoch;
    volatile int cookieSyncGen;

    SourceEngine engine(Cms.Site s) throws Exception {
        return SourceController.engine(this, s);
    }

    void ensureProxy(Cms.Config snapshot) throws IOException {
        SourceController.ensureProxy(this, snapshot);
    }

    void closeEngines() {
        CuratedSourceRace.clearCache();
        SourceController.closeEngines(this);
    }

    Rect consumePendingDetailOrigin() {
        Rect rect = pendingDetailOrigin;
        pendingDetailOrigin = null;
        return rect;
    }

    void cancelActiveTransition() {
        transitionSerial++;
        pendingPlayerTransition = false;
        PlayerTransitionHelper.TransitionHandle handle = activeTransition;
        activeTransition = null;
        if (handle != null) {
            handle.cancel();
        }
        glassFreezeController.forceUnfreeze();
    }

    static final class DetailPortalSelection {
        final View ambientPosterView;
        final View portalCardView;
        final RectF posterOriginPx;
        final Bitmap posterBitmap;

        DetailPortalSelection(
                View ambientPosterView,
                View portalCardView,
                RectF posterOriginPx,
                Bitmap posterBitmap) {
            this.ambientPosterView = ambientPosterView;
            this.portalCardView = portalCardView;
            this.posterOriginPx = posterOriginPx;
            this.posterBitmap = posterBitmap;
        }
    }

    private static boolean isIndependentPosterCardCandidate(View view) {
        if (view == null
                || view.getVisibility() != View.VISIBLE
                || view.getWidth() <= 0
                || view.getHeight() <= 0) {
            return false;
        }
        if (view instanceof MobileDetailScreen.PortraitBackdropView
                || view instanceof MobileDetailScreen.PosterHookImageView
                || view instanceof MobileImmersiveBackdropView
                || view instanceof ImmersivePoster.Backdrop) {
            return false;
        }
        if (view instanceof ImmersivePoster && ((ImmersivePoster) view).immersiveMode) {
            return false;
        }
        return true;
    }

    static DetailPortalSelection resolveDetailPortalSelection(View detailLayer) {
        if (detailLayer == null) {
            return new DetailPortalSelection(null, null, new RectF(0f, 0f, 0f, 0f), null);
        }
        View explicitCard = detailLayer.findViewWithTag("detail-poster-card");
        View coverView = detailLayer.findViewWithTag("detail-cover");
        View backdropView = detailLayer.findViewWithTag("detail-backdrop");

        View ambientPosterView = null;
        if (isIndependentPosterCardCandidate(explicitCard)) {
            ambientPosterView = explicitCard;
        } else if (backdropView != null
                && backdropView.getVisibility() == View.VISIBLE
                && backdropView.getWidth() > 0
                && backdropView.getHeight() > 0) {
            ambientPosterView = backdropView;
        } else if (isIndependentPosterCardCandidate(coverView)) {
            ambientPosterView = coverView;
        }

        View portalCard = null;
        if (isIndependentPosterCardCandidate(explicitCard)) {
            portalCard = explicitCard;
        } else if (isIndependentPosterCardCandidate(coverView)) {
            portalCard = coverView;
        }

        RectF originPx = new RectF(0f, 0f, 0f, 0f);
        Bitmap posterBitmap = null;
        if (portalCard != null) {
            Rect cardRect = new Rect();
            PlayerTransitionHelper.resolveDescendantRectInRoot(detailLayer, portalCard, cardRect);
            RectF candidateRect = new RectF(cardRect);
            if (PlayerTransitionHelper.isBoundedPosterCardRect(
                    candidateRect, detailLayer.getWidth(), detailLayer.getHeight())) {
                Bitmap extracted = extractDetailPosterBitmap(portalCard);
                if (extracted != null && !extracted.isRecycled()) {
                    originPx = candidateRect;
                    posterBitmap = extracted;
                }
            } else {
                portalCard = null;
            }
        }
        return new DetailPortalSelection(ambientPosterView, portalCard, originPx, posterBitmap);
    }

    static Bitmap extractDetailPosterBitmap(View posterView) {
        if (posterView instanceof MobileDetailScreen.PortraitBackdropView) {
            Bitmap bmp = ((MobileDetailScreen.PortraitBackdropView) posterView).getPosterBitmap();
            return (bmp != null && !bmp.isRecycled()) ? bmp : null;
        }
        if (posterView instanceof ImmersivePoster.Backdrop) {
            ImmersivePoster.Backdrop b = (ImmersivePoster.Backdrop) posterView;
            if (b.wideBitmap != null && !b.wideBitmap.isRecycled()) return b.wideBitmap;
            if (b.rawBitmap != null && !b.rawBitmap.isRecycled()) return b.rawBitmap;
        }
        if (posterView instanceof ImmersivePoster) {
            ImmersivePoster ip = (ImmersivePoster) posterView;
            Bitmap fromImage = extractImageViewBitmap(ip.image);
            if (fromImage != null) return fromImage;
            if (ip.backdrop != null
                    && ip.backdrop.rawBitmap != null
                    && !ip.backdrop.rawBitmap.isRecycled()) {
                return ip.backdrop.rawBitmap;
            }
            return null;
        }
        if (posterView instanceof ImageView) {
            return extractImageViewBitmap((ImageView) posterView);
        }
        return null;
    }

    private static Bitmap extractImageViewBitmap(ImageView imageView) {
        if (imageView == null) return null;
        Drawable d = imageView.getDrawable();
        if (d instanceof BitmapDrawable) {
            Bitmap bmp = ((BitmapDrawable) d).getBitmap();
            return (bmp != null && !bmp.isRecycled()) ? bmp : null;
        }
        return null;
    }

    private Runnable pendingOrientationUnlock;

    void cancelPendingOrientationUnlock() {
        if (pendingOrientationUnlock != null) {
            ui.removeCallbacks(pendingOrientationUnlock);
            pendingOrientationUnlock = null;
        }
    }

    static boolean isNaturalLandscapeMetrics(int rotation, int widthPx, int heightPx) {
        if (widthPx <= 0 || heightPx <= 0) return false;
        boolean rotatedQuarterTurn =
                rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        return rotatedQuarterTurn ? (heightPx > widthPx) : (widthPx >= heightPx);
    }

    static boolean isNaturalLandscapeDevice(Context ctx) {
        if (ctx == null) return false;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            Display display = wm != null ? wm.getDefaultDisplay() : null;
            if (display == null) return false;
            int rotation = display.getRotation();
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            if (Build.VERSION.SDK_INT >= 17) {
                display.getRealMetrics(dm);
            } else {
                display.getMetrics(dm);
            }
            return isNaturalLandscapeMetrics(rotation, dm.widthPixels, dm.heightPixels);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean shouldTemporaryLockPortraitOnPlayerExit(
            boolean isTv,
            boolean isTabletOrFoldable,
            boolean isNaturalLandscape,
            boolean preFullscreenPortrait,
            float smallestWidthDp) {
        return !isTv
                && !isTabletOrFoldable
                && !isNaturalLandscape
                && preFullscreenPortrait
                && smallestWidthDp > 0f
                && smallestWidthDp < 600f;
    }

    boolean shouldLockPortraitOnPlayerExit() {
        int swDp = 360;
        boolean tv = false;
        boolean tabOrFold = false;
        boolean natLand = false;
        try {
            tv = isTvDevice();
            if (getResources() != null && getResources().getConfiguration() != null) {
                int cfgSw = getResources().getConfiguration().smallestScreenWidthDp;
                if (cfgSw > 0) swDp = cfgSw;
            }
            tabOrFold = MobileRootShell.isTabletOrFoldable(this);
            natLand = isNaturalLandscapeDevice(this);
        } catch (Throwable ignored) {
        }
        return shouldTemporaryLockPortraitOnPlayerExit(
                tv,
                tabOrFold,
                natLand,
                PlaybackController.isPreFullscreenPortrait(this),
                swDp);
    }

    void unlockPortraitThenRestoreUserOrientation() {
        if (isTvDevice()) return;
        cancelPendingOrientationUnlock();
        if (shouldLockPortraitOnPlayerExit()) {
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            if (usableWidth > usableHeight && usableHeight > 0) {
                int tmp = usableWidth;
                usableWidth = usableHeight;
                usableHeight = tmp;
            }
            Runnable task =
                    new Runnable() {
                        @Override
                        public void run() {
                            if (pendingOrientationUnlock == this) {
                                pendingOrientationUnlock = null;
                            }
                            if (!isFinishing() && (current == null || !current.player)) {
                                setRequestedOrientation(
                                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
                            }
                        }
                    };
            pendingOrientationUnlock = task;
            ui.postDelayed(task, 360L);
        } else {
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
        }
    }

    void exitFullscreenPlayerChromeAndUnlockOrientation() {
        if (isTvDevice()) return;
        MobileBottomSheet.dismissAllActive(this);
        playerLocked = false;
        clearPlaybackLoading();
        stopWeb();
        stopMagnet();
        releasePlayer();
        PlaybackController.setShortDramaMode(this, false);
        applyMobileSystemBars(false);
        unlockPortraitThenRestoreUserOrientation();
    }

    void openScreenNow(Screen s, boolean history) {
        if (!isTvDevice() && s != null && s.player) {
            cancelPendingOrientationUnlock();
            MobileBottomSheet.dismissAllActive(this);
        } else if (!isTvDevice() && current != null && current.player && (s == null || !s.player)) {
            exitFullscreenPlayerChromeAndUnlockOrientation();
        }
        capture();
        if (history && current != null) back.push(current);
        current = s;
        s.render.run();
        if (!isTvDevice()
                && history
                && s != null
                && !s.player
                && !s.home
                && !suppressTransitionContentView
                && !MobilePosterTransition.isRunning()
                && root != null) {
            MobileMotion.animateScreenReveal(root, false);
        }
        restore(s);
    }

    void open(Screen s, boolean history) {
        MobileActorProfileScreen.dismissImmediately(this);
        dismissOnboarding();
        cancelActiveTransition();
        if (!history && !isTvDevice()) {
            MobilePosterTransition.clearSavedState(this);
        }
        boolean detailToPlayer =
                s != null
                        && s.player
                        && pendingLiveHandoff == null
                        && current != null
                        && !current.player
                        && !miniMode
                        && layoutReady
                        && root != null
                        && root.getWidth() > 0
                        && root.getHeight() > 0;
        if (!detailToPlayer) {
            openScreenNow(s, history);
            return;
        }

        final View detailLayer = root;
        DetailPortalSelection portal = resolveDetailPortalSelection(detailLayer);
        RectF posterOriginPx = portal.posterOriginPx;
        float posterRadiusPx = portal.posterBitmap != null ? dp(16) : 0f;
        Rect safeInsetsPx = new Rect(0, statusBarHeight(), 0, navigationBarHeight());

        if (Build.VERSION.SDK_INT >= 33 && !isTvDevice() && !reduced) {
            Bitmap backdrop = PlayerTransitionHelper.captureDownsampledBackdrop(detailLayer);
            if (backdrop != null) {
                openScreenNow(s, history);
                activeTransition =
                        PlayerTransitionHelper.startDetailToPlayerTransition(
                                root,
                                null,
                                null,
                                backdrop,
                                true,
                                portal.posterBitmap,
                                posterOriginPx,
                                posterRadiusPx,
                                safeInsetsPx,
                                false,
                                false,
                                glassFreezeController,
                                () -> activeTransition = null);
                return;
            }
        }

        final int serial = ++transitionSerial;
        pendingPlayerTransition = true;
        PlayerTransitionHelper.TransitionHandle handle =
                PlayerTransitionHelper.startDetailToPlayerTransition(
                        null,
                        detailLayer,
                        portal.ambientPosterView,
                        null,
                        false,
                        null,
                        posterOriginPx,
                        posterRadiusPx,
                        safeInsetsPx,
                        isTvDevice(),
                        reduced,
                        glassFreezeController,
                        () -> {
                            pendingPlayerTransition = false;
                            if (serial != transitionSerial
                                    || isFinishing()
                                    || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) {
                                return;
                            }
                            activeTransition = null;
                            openScreenNow(s, history);
                        });
        if (serial == transitionSerial && pendingPlayerTransition) {
            activeTransition = handle;
        }
    }

    static boolean shouldPostOnboardingContainerFocus(boolean tvMode) {
        return !tvMode;
    }

    static final class OnboardingFinishCoordinator {
        private final int initialScale;
        private boolean followUpActionRequested;
        private boolean recreateScheduled;
        private boolean recreateExecuted;

        OnboardingFinishCoordinator(int initialScale) {
            this.initialScale = initialScale;
        }

        boolean onFinished(int currentScale, Runnable postDeferredRecreate, Runnable restoreFocus) {
            if (currentScale != initialScale) {
                if (!followUpActionRequested && !recreateScheduled) {
                    recreateScheduled = true;
                    if (postDeferredRecreate != null) {
                        postDeferredRecreate.run();
                    }
                }
                return true;
            }
            if (!followUpActionRequested && restoreFocus != null) {
                restoreFocus.run();
            }
            return false;
        }

        boolean runDeferredRecreateIfStillNeeded(boolean activityAlive, Runnable recreateAction) {
            if (followUpActionRequested || recreateExecuted || !activityAlive) {
                recreateScheduled = false;
                return false;
            }
            recreateScheduled = false;
            recreateExecuted = true;
            if (recreateAction != null) {
                recreateAction.run();
            }
            return true;
        }

        boolean beginFollowUpAction(boolean activityAlive) {
            followUpActionRequested = true;
            recreateScheduled = false;
            return activityAlive && !recreateExecuted;
        }

        boolean isRecreateScheduled() {
            return recreateScheduled;
        }

        boolean isRecreateExecuted() {
            return recreateExecuted;
        }
    }

    void showOnboarding(boolean isReplay) {
        if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
        if (root == null) return;
        if (current != null && current.player && !miniMode) return;
        dismissOnboarding();
        cancelActiveTransition();

        final int initialScale = prefs.getInt(Prefs.UI_SCALE_PERCENT, 100);
        final OnboardingFinishCoordinator finishCoordinator =
                new OnboardingFinishCoordinator(initialScale);
        boolean reduceTransparency = prefs.getBoolean(Prefs.REDUCED_TRANSPARENCY, false);
        OnboardingScreen screen =
                new OnboardingScreen(
                        this,
                        isTvDevice(),
                        reduced,
                        reduceTransparency,
                        initialScale,
                        new OnboardingScreen.Callbacks() {
                            @Override
                            public void onImportConfig(String initialEmptyUrl) {
                                if (activeOnboarding != null) {
                                    activeOnboarding.getController().complete(false);
                                }
                                dismissOnboarding();
                                boolean alive =
                                        !isFinishing()
                                                && (Build.VERSION.SDK_INT < 17 || !isDestroyed());
                                if (finishCoordinator.beginFollowUpAction(alive)) {
                                    importDialog();
                                }
                            }

                            @Override
                            public void onOpenSync() {
                                if (activeOnboarding != null) {
                                    activeOnboarding.getController().complete(false);
                                }
                                dismissOnboarding();
                                boolean alive =
                                        !isFinishing()
                                                && (Build.VERSION.SDK_INT < 17 || !isDestroyed());
                                if (finishCoordinator.beginFollowUpAction(alive) && !privateMode) {
                                    CloudSyncDialog.show(
                                            MainActivity.this, MainActivity.this::refresh);
                                }
                            }

                            @Override
                            public void onPersonalizationChanged(
                                    boolean reduceMotion,
                                    boolean nextReduceTransparency,
                                    int uiScalePercent) {
                                prefs.edit()
                                        .putBoolean(Prefs.REDUCED, reduceMotion)
                                        .putBoolean(
                                                Prefs.REDUCED_TRANSPARENCY, nextReduceTransparency)
                                        .putInt(Prefs.UI_SCALE_PERCENT, uiScalePercent)
                                        .apply();
                                reduced = reduceMotion;
                                if (onboardingAurora != null) {
                                    onboardingAurora.setReducedMotion(reduceMotion);
                                }
                                if (root != null) {
                                    com.pilipala.glass.GlassworkSurface.invalidateBackdrop(root);
                                }
                            }

                            @Override
                            public void onFinished(boolean skipped) {
                                dismissOnboarding();
                                int nextScale = prefs.getInt(Prefs.UI_SCALE_PERCENT, 100);
                                finishCoordinator.onFinished(
                                        nextScale,
                                        () ->
                                                ui.post(
                                                        () -> {
                                                            boolean alive =
                                                                    !isFinishing()
                                                                            && (Build.VERSION
                                                                                                    .SDK_INT
                                                                                            < 17
                                                                                    || !isDestroyed());
                                                            finishCoordinator
                                                                    .runDeferredRecreateIfStillNeeded(
                                                                            alive,
                                                                            MainActivity.this
                                                                                    ::recreate);
                                                        }),
                                        () -> {
                                            if (current != null) {
                                                restore(current);
                                            }
                                        });
                            }
                        });
        screen.setTag("onboarding-screen");
        if (isTvDevice()) {
            screen.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        } else {
            AuroraSurfaceView aurora = new AuroraSurfaceView(this);
            aurora.setReducedMotion(reduced);
            onboardingAurora = aurora;
            screen.setBackgroundLayer(aurora);
        }

        savedOnboardingFocusability.clear();
        savedOnboardingViewFocusable.clear();
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (child instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) child;
                savedOnboardingFocusability.put(vg, vg.getDescendantFocusability());
                vg.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            } else if (child.isFocusable()) {
                savedOnboardingViewFocusable.put(child, Boolean.TRUE);
                child.setFocusable(false);
            }
        }
        activeOnboarding = screen;
        root.addView(screen, new FrameLayout.LayoutParams(-1, -1));
        if (shouldPostOnboardingContainerFocus(isTvDevice())) {
            screen.post(screen::requestFocus);
        }
    }

    void dismissOnboarding() {
        OnboardingScreen screen = activeOnboarding;
        activeOnboarding = null;
        if (onboardingAurora != null) {
            onboardingAurora.setActive(false);
            onboardingAurora = null;
        }
        if (screen != null && screen.getParent() instanceof ViewGroup) {
            ((ViewGroup) screen.getParent()).removeView(screen);
        }
        for (Map.Entry<ViewGroup, Integer> entry : savedOnboardingFocusability.entrySet()) {
            entry.getKey().setDescendantFocusability(entry.getValue());
        }
        savedOnboardingFocusability.clear();
        for (Map.Entry<View, Boolean> entry : savedOnboardingViewFocusable.entrySet()) {
            entry.getKey().setFocusable(entry.getValue());
        }
        savedOnboardingViewFocusable.clear();
    }

    void capture() {
        if (current != null) {
            View f = getCurrentFocus();
            if (f != null && f.getTag() instanceof String) current.focus = (String) f.getTag();
            if (scroll != null) current.scroll = scroll.getScrollY();
        }
    }

    /** Last focus placed by the app rather than the user; late content may replace only this. */
    View autoFocus;

    void restore(Screen s) {
        ui.post(
                () -> {
                    if (current != s) return;
                    if (scroll != null) scroll.scrollTo(0, s.scroll);
                    if (!isTvDevice()) return;
                    View target = s.focus == null ? null : root.findViewWithTag(s.focus);
                    if (target != null
                            && (!target.isShown() || !target.isFocusable() || !target.isEnabled()))
                        target = null;
                    if (target != null) {
                        target.requestFocus();
                        autoFocus = target;
                    } else {
                        View first = root.findViewWithTag("primary");
                        if (first == null) first = root.findViewWithTag("detail-play");
                        if (first == null && s.home) {
                            first = s.retainedHome == null ? null : s.retainedHome.topTarget();
                            if (first == null) first = root.findViewWithTag("home-tab:0");
                            if (first == null) first = root.findViewWithTag("source-switcher");
                        }
                        if (first != null
                                && (!first.isShown() || !first.isFocusable() || !first.isEnabled()))
                            first = null;
                        if (first == null) first = root.findViewWithTag("nav-home");
                        if (first == null) {
                            ArrayList<View> available = new ArrayList<>();
                            body.addFocusables(available, View.FOCUS_FORWARD);
                            if (!available.isEmpty()) first = available.get(0);
                        }
                        if (first != null) first.requestFocus();
                        autoFocus = first;
                    }
                });
    }

    void refresh() {
        capture();
        Screen s = current;
        s.render.run();
        restore(s);
    }

    void renderReturn(Screen screen) {
        if (!isTvDevice() && screen.mobileHome != null && screen.mobileHome.resume()) return;
        if (isTvDevice() && screen.retainedHome != null && screen.retainedHome.resume()) return;
        screen.render.run();
    }

    @Override
    public void onBackPressed() {
        if (RemoteNoticeManager.get(this).handleBackPressed(this)) {
            return;
        }
        if (MobileWebLivePlayer.handleBack()) {
            return;
        }
        if (MobileActorProfileScreen.handleBackPressed(this)) {
            return;
        }
        if (activeOnboarding != null) {
            activeOnboarding.handleBackPressed();
            return;
        }
        if (pendingPlayerTransition) {
            cancelActiveTransition();
            return;
        }
        cancelActiveTransition();
        if (markerHost != null) {
            markerHost.cancel();
            return;
        }
        if (current != null && current.player && !miniMode && playerLocked) {
            PlaybackController.revealLockedHint(this);
            return;
        }
        if (PlaybackController.returnToPortraitInline(this)) return;
        if (!isTvDevice()
                && current != null
                && current.mobileDetail
                && inlinePlayer != null
                && !inlinePlayer.isClosed()) {
            inlinePlayer.closeAndNotify();
            return;
        }
        if (playbackLoading != null) {
            changingMiniEpisode = false;
            clearPlaybackLoading();
            cancelPageRequests();
            stopWeb();
            if (current != null && current.player && !prepared) {
                if (playerChrome != null) playerChrome.setLoading(false);
                if (playStatus != null) playStatus.setText("已取消加载");
                showControls(true);
            }
            return;
        }
        if (current != null && current.player) {
            if (!miniMode && playbackControls != null) {
                if (controlsVisible) showControls(false);
                else if (isLive() || isCast() || !isTvDevice()) leavePlayback();
                else minimizePlayback();
                return;
            }
            if (miniMode) {
                exitFullscreenPlayerChromeAndUnlockOrientation();
                if (!back.isEmpty()) back.pop();
                if (!back.isEmpty()) {
                    current = back.pop();
                    renderReturn(current);
                    restore(current);
                } else {
                    current = new Screen(this::home);
                    renderReturn(current);
                }
                return;
            }
        }
        if (current != null && current.home) {
            if (!isTvDevice() && mobileShell != null && mobileShell.handleBack()) {
                return;
            }
            while (!back.isEmpty()) {
                Screen candidate = back.pop();
                if (candidate == null) continue;
                if (!isTvDevice()
                        && candidate.mobileHome != null
                        && (candidate.mobileHome.destroyed
                                || candidate.mobileHome == mobileShell)) {
                    continue;
                }
                capture();
                current = candidate;
                renderReturn(current);
                restore(current);
                return;
            }
            if (mobileShell != null && mobileShell.handleBack()) {
                return;
            }
            releasePlayer();
            exitApp();
            return;
        }
        if (current != null
                && "mobile-wallet-page".equals(current.focus)
                && MobileWalletCardDeck.handleStandaloneBackPressed()) {
            return;
        }
        if (!back.isEmpty()) {
            if (!isTvDevice()) {
                while (!back.isEmpty()) {
                    Screen peeked = back.peek();
                    if (peeked != null
                            && peeked.mobileHome != null
                            && peeked.mobileHome.destroyed
                            && back.size() > 1) {
                        back.pop();
                    } else {
                        break;
                    }
                }
            }
            if (!isTvDevice() && MobilePosterTransition.tryAnimatedBack(this)) {
                return;
            }
            capture();
            boolean wasFullscreenPlayer = !isTvDevice() && current != null && current.player;
            current = back.pop();
            if (wasFullscreenPlayer && (current == null || !current.player)) {
                exitFullscreenPlayerChromeAndUnlockOrientation();
            }
            renderReturn(current);
            if (!isTvDevice() && current != null && !current.player && root != null) {
                MobileMotion.animateScreenReveal(root, true);
            }
            restore(current);
        } else if (isTvDevice()) {
            confirmExitApp();
        } else {
            releasePlayer();
            exitApp();
        }
    }

    void confirmExitApp() {
        if (appDialog != null && appDialog.isShowing()) return;
        AppDialog dialog =
                new AppDialog.Builder(this)
                        .setTitle("退出应用")
                        .setMessage("确定要退出 Marco Movie 吗？")
                        .setNegativeButton("取消", null)
                        .setPositiveButton(
                                "退出应用",
                                (d, w) -> {
                                    releasePlayer();
                                    exitApp();
                                })
                        .show();
        Button cancelBtn = dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE);
        Button exitBtn = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (cancelBtn != null && exitBtn != null) {
            cancelBtn.setNextFocusLeftId(cancelBtn.getId());
            cancelBtn.setNextFocusRightId(exitBtn.getId());
            cancelBtn.setNextFocusUpId(cancelBtn.getId());
            cancelBtn.setNextFocusDownId(cancelBtn.getId());
            exitBtn.setNextFocusLeftId(cancelBtn.getId());
            exitBtn.setNextFocusRightId(exitBtn.getId());
            exitBtn.setNextFocusUpId(exitBtn.getId());
            exitBtn.setNextFocusDownId(exitBtn.getId());
        }
        if (cancelBtn != null) {
            cancelBtn.requestFocus();
        }
    }

    volatile boolean allowSystemFinish;
    static final long BACKGROUND_RACE_FINISH_GRACE_MS = 3500L;
    final java.util.concurrent.atomic.AtomicInteger backgroundRaceDepth =
            new java.util.concurrent.atomic.AtomicInteger(0);
    volatile long lastBackgroundRaceEndedAtMs;
    static final ThreadLocal<String> ACTIVE_EXTENSION_SITE_KEY = new ThreadLocal<>();
    static final long QUARANTINED_FINISH_TTL_MS = 30_000L;
    static final java.util.Set<String> QUARANTINED_FINISH_SITES =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    private static final java.util.concurrent.ConcurrentHashMap<String, Long>
            QUARANTINED_FINISH_TIMESTAMPS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Object QUARANTINE_LOCK = new Object();

    static void markSiteFinishQuarantined(String siteKey) {
        markSiteFinishQuarantined(siteKey, System.currentTimeMillis());
    }

    static void markSiteFinishQuarantined(String siteKey, long nowMs) {
        if (siteKey == null || siteKey.isEmpty()) return;
        synchronized (QUARANTINE_LOCK) {
            QUARANTINED_FINISH_SITES.add(siteKey);
            QUARANTINED_FINISH_TIMESTAMPS.put(siteKey, nowMs);
        }
    }

    static void pruneExpiredQuarantinedFinishSites() {
        pruneExpiredQuarantinedFinishSites(System.currentTimeMillis());
    }

    static void pruneExpiredQuarantinedFinishSites(long nowMs) {
        synchronized (QUARANTINE_LOCK) {
            for (java.util.Iterator<java.util.Map.Entry<String, Long>> it =
                            QUARANTINED_FINISH_TIMESTAMPS.entrySet().iterator();
                    it.hasNext(); ) {
                java.util.Map.Entry<String, Long> e = it.next();
                if (e.getValue() == null || nowMs - e.getValue() >= QUARANTINED_FINISH_TTL_MS) {
                    it.remove();
                    QUARANTINED_FINISH_SITES.remove(e.getKey());
                }
            }
        }
    }

    static void clearSiteFinishQuarantine(String siteKey) {
        synchronized (QUARANTINE_LOCK) {
            if (siteKey == null || siteKey.isEmpty()) {
                QUARANTINED_FINISH_SITES.clear();
                QUARANTINED_FINISH_TIMESTAMPS.clear();
                return;
            }
            QUARANTINED_FINISH_SITES.remove(siteKey);
            QUARANTINED_FINISH_TIMESTAMPS.remove(siteKey);
        }
    }

    void beginBackgroundRace() {
        backgroundRaceDepth.incrementAndGet();
    }

    void endBackgroundRace() {
        lastBackgroundRaceEndedAtMs = System.currentTimeMillis();
        int rem = backgroundRaceDepth.decrementAndGet();
        if (rem < 0) {
            backgroundRaceDepth.set(0);
        }
    }

    void exitApp() {
        allowSystemFinish = true;
        super.finish();
    }

    static boolean shouldPopScreenOnPluginFinish(
            boolean isHome, boolean isPlayer, boolean hasBackStack) {
        return !isHome && !isPlayer && hasBackStack;
    }

    static boolean shouldSuppressPluginFinish(
            boolean isPlayer, int raceDepth, boolean onBackgroundThread, boolean onSearchTab) {
        return shouldSuppressPluginFinish(
                isPlayer, raceDepth, onBackgroundThread, onSearchTab, -1L);
    }

    static boolean shouldSuppressPluginFinish(
            boolean isPlayer,
            int raceDepth,
            boolean onBackgroundThread,
            boolean onSearchTab,
            long msSinceBackgroundRaceEnd) {
        return isPlayer
                || raceDepth > 0
                || onBackgroundThread
                || onSearchTab
                || (msSinceBackgroundRaceEnd >= 0L
                        && msSinceBackgroundRaceEnd <= BACKGROUND_RACE_FINISH_GRACE_MS);
    }

    private void interceptPluginFinish() {
        String offendingSite = ACTIVE_EXTENSION_SITE_KEY.get();
        if (offendingSite != null && !offendingSite.isEmpty()) {
            markSiteFinishQuarantined(offendingSite);
            CuratedSourceRace.recordOutcome(offendingSite, false, 15000L);
        }
        AppLog.w(
                "PluginGuard",
                "intercepted unexpected Activity.finish() from extension"
                        + (offendingSite != null && !offendingSite.isEmpty()
                                ? " site=" + offendingSite
                                : ""),
                new Throwable());
        // Never disrupt an active playback session when a background spider/netdisk extension
        // unexpectedly calls Activity.finish().
        if (current != null && current.player) {
            ui.post(
                    () -> {
                        if (!isDestroyed() && !allowSystemFinish) {
                            toast("当前片源扩展触发退出请求，已拦截保护播放");
                        }
                    });
            return;
        }
        boolean onBgThread = android.os.Looper.myLooper() != android.os.Looper.getMainLooper();
        boolean onSearchTab =
                mobileShell != null
                        && current != null
                        && current.home
                        && MobileRootShell.activeTab == MobileRootShell.TAB_SEARCH;
        long raceEndMs = lastBackgroundRaceEndedAtMs;
        long msSinceRaceEnd = raceEndMs > 0L ? (System.currentTimeMillis() - raceEndMs) : -1L;
        if (shouldSuppressPluginFinish(
                false, backgroundRaceDepth.get(), onBgThread, onSearchTab, msSinceRaceEnd)) {
            return;
        }
        generation++;
        ui.post(
                () -> {
                    if (isDestroyed() || allowSystemFinish) return;
                    final String recoveryMsg = "当前片源主动拒绝运行，已拦截退出请求；请返回或切换其他片源";
                    if (current != null
                            && shouldPopScreenOnPluginFinish(
                                    current.home, current.player, !back.isEmpty())) {
                        cancelPageRequests();
                        generation++;
                        current = back.pop();
                        renderReturn(current);
                        restore(current);
                        toast(recoveryMsg);
                    } else {
                        cancelPageRequests();
                        if (mobileShell != null) {
                            mobileShell.showSourceRejectedRecovery(recoveryMsg);
                        }
                        toast(recoveryMsg);
                    }
                });
    }

    @Override
    public void finish() {
        if (allowSystemFinish || switchingPrivacy) {
            super.finish();
            return;
        }
        interceptPluginFinish();
    }

    @Override
    public void finishAffinity() {
        if (allowSystemFinish || switchingPrivacy) {
            super.finishAffinity();
            return;
        }
        interceptPluginFinish();
    }

    @Override
    public void finishAndRemoveTask() {
        if (allowSystemFinish || switchingPrivacy) {
            super.finishAndRemoveTask();
            return;
        }
        interceptPluginFinish();
    }

    void minimizePlayback() {
        PlaybackController.minimizePlayback(this);
    }

    void expandPlayback() {
        PlaybackController.expandPlayback(this);
    }

    /**
     * Pure-JVM toast layout policy returning {@code {bottomMargin, rightMargin, maxWidth}}.
     *
     * <p>Prevents two layout bugs: (1) computing maxWidth from an unlaid-out root ({@code parentW
     * == 0}) which collapsed toasts into an 80dp-wide vertical column, and (2) subtracting a
     * full-width top dock's width as {@code rightMargin} as if it were a right vertical rail.
     */
    static int[] computeToastLayout(
            int containerW,
            int dockW,
            int dockH,
            int dockGravity,
            int dockBottomMargin,
            int dockRightMargin,
            int dp10,
            int dp24,
            int dp32,
            int minWidthPx,
            int maxCapPx) {
        int safeW = Math.max(dp32 * 4, containerW);
        int bottomMargin = dp24;
        int rightMargin = 0;
        if (dockW > 0 || dockH > 0) {
            int vGrav = dockGravity & Gravity.VERTICAL_GRAVITY_MASK;
            int hGrav = dockGravity & Gravity.HORIZONTAL_GRAVITY_MASK;
            if (vGrav == Gravity.BOTTOM) {
                bottomMargin = Math.max(bottomMargin, dockH + dockBottomMargin + dp10);
            } else if (vGrav != Gravity.TOP
                    && hGrav == Gravity.RIGHT
                    && dockW > 0
                    && dockW < safeW / 2) {
                rightMargin = dockW + dockRightMargin + dp10;
            }
        }
        int availW = Math.max(dp32 * 3, safeW - rightMargin - dp32);
        int preferredCap = Math.min(maxCapPx, Math.round(availW * 0.78f));
        int maxWidth = Math.min(availW, Math.max(minWidthPx, preferredCap));
        return new int[] {bottomMargin, rightMargin, maxWidth};
    }

    void toast(String message) {
        final FrameLayout parent = root;
        if (parent == null) return;
        View previous = parent.findViewWithTag("app-toast");
        if (previous != null && previous.getParent() == parent) parent.removeView(previous);
        TextView tip = text(message, 14.5f, WHITE);
        tip.setTypeface(
                android.graphics.Typeface.create(
                        "sans-serif-medium", android.graphics.Typeface.NORMAL));
        tip.setGravity(Gravity.CENTER);
        tip.setMaxLines(3);
        tip.setLineSpacing(dp(2.5f), 1f);
        tip.setPadding(dp(24), dp(12), dp(24), dp(12));
        GradientDrawable pillBg = bg(0xeb141922, 999);
        pillBg.setStroke(Math.max(1, dp(1)), 0x3bffffff);
        tip.setBackground(pillBg);
        UiCompat.setElevation(tip, dp(20));
        tip.setTag("app-toast");
        FrameLayout.LayoutParams size =
                new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        int containerW = parent.getWidth() > 0 ? parent.getWidth() : windowWidth();
        int containerH = parent.getHeight() > 0 ? parent.getHeight() : windowHeight();
        int dockW = 0;
        int dockH = 0;
        int dockGravity = 0;
        int dockBottomMargin = 0;
        int dockRightMargin = 0;
        View dock = parent.findViewWithTag("home-dock");
        if (dock != null
                && dock.getVisibility() == View.VISIBLE
                && dock.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams rail = (FrameLayout.LayoutParams) dock.getLayoutParams();
            dockW = Math.max(dock.getWidth(), rail.width > 0 ? rail.width : 0);
            dockH = Math.max(dock.getHeight(), rail.height > 0 ? rail.height : 0);
            dockGravity = rail.gravity;
            dockBottomMargin = rail.bottomMargin;
            dockRightMargin = rail.rightMargin;
            UiCompat.setElevation(tip, Math.max(dp(20), dock.getElevation() + dp(4)));
        }
        int[] layout =
                computeToastLayout(
                        containerW,
                        dockW,
                        dockH,
                        dockGravity,
                        dockBottomMargin,
                        dockRightMargin,
                        dp(10),
                        dp(28),
                        dp(40),
                        dp(260),
                        dp(560));
        size.bottomMargin = layout[0];
        size.rightMargin = layout[1];
        android.graphics.Rect visible = new android.graphics.Rect();
        parent.getWindowVisibleDisplayFrame(visible);
        if (parent.getHeight() > 0 && visible.bottom > 0) {
            int[] xy = new int[2];
            parent.getLocationOnScreen(xy);
            int keyboardInset = xy[1] + containerH - visible.bottom;
            if (keyboardInset > dp(48) && keyboardInset < containerH) {
                size.bottomMargin = Math.max(size.bottomMargin, keyboardInset + dp(12));
            }
        }
        tip.setMaxWidth(layout[2]);
        parent.addView(tip, size);
        ui.postDelayed(() -> parent.removeView(tip), 2600);
    }

    void cancelPageRequests() {
        for (Future<?> request : pageRequests) request.cancel(true);
        pageRequests.clear();
        ((ThreadPoolExecutor) worker).purge();
        ((ThreadPoolExecutor) details).purge();
    }

    Future<?> submitPage(Runnable task) {
        Future<?> request = RequestScope.submit(worker, task);
        for (int i = pageRequests.size() - 1; i >= 0; i--) {
            if (pageRequests.get(i).isDone()) pageRequests.remove(i);
        }
        pageRequests.add(request);
        return request;
    }

    Future<?> loadDetail(Cms.Site site, String id, Done<Cms.Video> done) {
        return SourceController.loadDetail(this, site, id, done);
    }

    Future<?> loadDetail(Cms.Site site, String id, Done<Cms.Video> done, Done<Throwable> onError) {
        return SourceController.loadDetail(this, site, id, done, onError);
    }

    <T> void load(String label, Work<T> task, Done<T> done) {
        SourceController.load(this, label, task, done);
    }

    String message(Throwable e) {
        return SourceController.message(e);
    }

    void notice(String s) {
        if (!isTvDevice()) {
            if (isFinishing() || (Build.VERSION.SDK_INT >= 17 && isDestroyed())) return;
            MobileTheme.Palette p = MobileTheme.of(this);
            LinearLayout box = vertical();
            box.setPadding(dp(2), dp(2), dp(2), dp(2));
            TextView msg = text(s == null ? "" : s, 14.5f, p.textPrimary);
            msg.setLineSpacing(dp(4), 1f);
            box.addView(msg, new LinearLayout.LayoutParams(-1, -2));
            gap(box, 18);
            final MobileBottomSheet.SheetHandle[] hRef = new MobileBottomSheet.SheetHandle[1];
            TextView ok = text("知道了", 15f, p.accentOnFill);
            ok.setTypeface(null, android.graphics.Typeface.BOLD);
            ok.setGravity(android.view.Gravity.CENTER);
            ok.setMinimumHeight(dp(46));
            ok.setPadding(dp(16), dp(12), dp(16), dp(12));
            ok.setBackground(bg(p.accent, 14));
            MobileMotion.bindPress(ok, 0.96f);
            ok.setOnClickListener(
                    v -> {
                        if (hRef[0] != null) hRef[0].dismiss();
                    });
            box.addView(ok, new LinearLayout.LayoutParams(-1, -2));
            hRef[0] = MobileBottomSheet.showHandle(this, "提示", null, null, null, box, true);
            return;
        }
        new AppDialog.Builder(this).setMessage(s).setPositiveButton("知道了", null).show();
    }

    void learnTitles(List<Cms.Video> videos) {
        SourceController.learnTitles(this, videos);
    }

    void initializePhonetic() {
        final boolean publicSpace = !privateMode;
        final SharedPreferences target = prefs;
        worker.execute(
                () -> {
                    try {
                        PhoneticSearchIndex dictionary;
                        synchronized (MainActivity.class) {
                            if (sharedPhoneticDictionary == null)
                                sharedPhoneticDictionary =
                                        new PhoneticSearchIndex(
                                                getAssets().open("search/pinyin-characters.tsv"),
                                                getAssets().open("search/pinyin-phrases.dict.yaml"),
                                                getAssets().open("search/title-phrases.txt"));
                            dictionary = sharedPhoneticDictionary;
                        }
                        final PhoneticSearchIndex index = dictionary.newSession(publicSpace);
                        // Old cache/history stay byte-for-byte intact. They have no learning
                        // provenance,
                        // so rebuild suggestions from newly observed public titles instead of
                        // importing.
                        if (publicSpace)
                            try {
                                org.json.JSONArray saved =
                                        new org.json.JSONArray(
                                                target.getString(
                                                        Prefs.PHONETIC_PUBLIC_TITLES_V2, "[]"));
                                for (int i = 0; i < saved.length(); i++)
                                    index.learn(saved.optString(i));
                            } catch (Exception ignored) {
                            }
                        ui.post(
                                () -> {
                                    try {
                                        if (!isDestroyed()
                                                && !isFinishing()
                                                && !switchingPrivacy
                                                && publicSpace == !privateMode
                                                && prefs == target) phonetic = index;
                                    } finally {
                                        phoneticReady.countDown();
                                    }
                                });
                    } catch (Exception ignored) {
                        phoneticReady.countDown();
                    }
                });
    }

    void sourceAction(Cms.Site site, String action) {
        SourceController.sourceAction(this, site, action);
    }

    void pickDanmaku() {
        SourceController.pickDocument(this, 43, "当前设备没有系统文件选择器，请先安装文件管理器。");
    }

    boolean resumePlayerAfterSubtitlePick;
    int pendingResumeAfterSubtitlePickTicket = -1;
    long pendingResumeAfterSubtitlePickUntilMs;

    void pickSubtitle() {
        pendingResumeAfterSubtitlePickTicket = -1;
        pendingResumeAfterSubtitlePickUntilMs = 0L;
        boolean activePlaying = false;
        try {
            activePlaying = player != null && prepared && (playing || player.isPlaying());
        } catch (Throwable ignored) {
        }
        resumePlayerAfterSubtitlePick = activePlaying;
        SourceController.pickDocument(this, 42, "当前设备没有系统文件选择器，可安装文件管理器后再导入字幕。");
    }

    static final String FIRST_RUN_DECLARATION =
            "本产品仅为播放工具，不内置、不提供、不托管任何影视资源或配置地址。请自行合法获取内容与配置，并确保拥有相应使用权。";

    void home() {
        if (!isTvDevice()) {
            back.clear();
            MobilePosterTransition.clearSavedState(this);
        }
        if (current != null) current.home = true;
        MobileShell.show(this);
    }

    void chooseSources() {
        SourcePicker.show(this);
    }

    void importDialog() {
        if (!isTvDevice()) {
            MobileShell.showMobileImportDialog(this);
            return;
        }
        if (phoneConfig != null) phoneConfig.close();
        phoneConfig = new PhoneConfigDialog(this);
        phoneConfig.show();
    }

    void addressImportDialog() {
        SourceController.addressImportDialog(this);
    }

    void pickConfig() {
        SourceController.pickDocument(this, 41, "当前设备没有系统文件选择器。请安装文件管理器，或使用配置地址导入。");
    }

    void runWithCameraPermission(Runnable action) {
        if (action == null) return;
        if (Build.VERSION.SDK_INT < 23
                || checkSelfPermission(android.Manifest.permission.CAMERA)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            action.run();
            return;
        }
        pendingCameraAction = action;
        requestPermissions(
                new String[] {android.Manifest.permission.CAMERA}, REQ_CAMERA_PERMISSION);
    }

    void pickQrImage(MobileQrScannerDialog.UriCallback callback) {
        if (callback == null) return;
        pendingQrImageCallback = callback;
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(intent, "选择包含二维码的图片"), REQ_PICK_QR_IMAGE);
        } catch (Throwable err) {
            pendingQrImageCallback = null;
            toast("无法打开系统相册，请改用摄像头扫码或粘贴链接");
        }
    }

    void pickBadgePackFile(MobileQrScannerDialog.UriCallback callback) {
        if (callback == null) return;
        pendingBadgePackCallback = callback;
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("*/*");
            intent.putExtra(
                    Intent.EXTRA_MIME_TYPES,
                    new String[] {
                        "application/zip",
                        "application/x-zip-compressed",
                        "application/json",
                        "text/plain",
                        "application/octet-stream"
                    });
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(
                    Intent.createChooser(intent, "选择媒体徽章包 (.zip / .json)"), REQ_PICK_BADGE_PACK);
        } catch (Throwable err) {
            pendingBadgePackCallback = null;
            toast("无法打开系统文件选择器，请改用链接导入");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == MobileProfile.PICK_AVATAR || request == MobileProfile.PICK_PRIVATE_AVATAR) {
            if (result == RESULT_OK
                    && data != null
                    && data.getData() != null
                    && privateMode == (request == MobileProfile.PICK_PRIVATE_AVATAR)) {
                MobileProfile.importAvatar(this, data.getData());
            }
            return;
        }
        if (request == REQ_PICK_QR_IMAGE) {
            MobileQrScannerDialog.UriCallback cb = pendingQrImageCallback;
            pendingQrImageCallback = null;
            if (cb != null) {
                cb.onUriPicked(result == RESULT_OK && data != null ? data.getData() : null);
            }
            return;
        }
        if (request == REQ_PICK_BADGE_PACK) {
            MobileQrScannerDialog.UriCallback cb = pendingBadgePackCallback;
            pendingBadgePackCallback = null;
            if (cb != null) {
                cb.onUriPicked(result == RESULT_OK && data != null ? data.getData() : null);
            }
            return;
        }
        SourceController.onActivityResult(this, request, result, data);
    }

    void saveConfig(Cms.Config c, String origin) throws Exception {
        SourceController.saveConfig(this, c, origin);
    }

    void categories(Cms.Site s) {
        CatalogScreen.categories(this, s);
    }

    void videos(Cms.Site s, String cat, String title, int page, String search) {
        CatalogScreen.videos(this, s, cat, title, page, search);
    }

    void cancelArtwork() {
        ImageLoader.cancel(this);
    }

    void poster(String address, ImageView image) {
        poster(address, image, false);
    }

    void poster(String address, ImageView image, boolean detail) {
        ImageLoader.poster(this, address, image, detail);
    }

    void detail(Cms.Site s, Cms.Video listing) {
        detail(s, listing, null);
    }

    void detail(Cms.Site s, Cms.Video listing, Cms.Video ready) {
        if (!isTvDevice()) {
            MobileDetailScreen.show(this, s, listing, ready);
            return;
        }
        DetailScreen.show(this, s, listing, ready);
        if (root != null && android.os.Build.VERSION.SDK_INT > 23) {
            activeTransition = PlayerTransitionHelper.animateTvPageFade(root, true, reduced, null);
        }
    }

    void renderEpisodes(
            Cms.Site site, Cms.Video video, int lineIndex, int page, LinearLayout panel) {
        DetailScreen.renderEpisodes(this, site, video, lineIndex, page, panel, null);
    }

    void liveSources() {
        if (!isTvDevice()) {
            MobileShell.activeTab = 2;
            open(new Screen(this::home), false);
            return;
        }
        LiveController.liveSources(this);
    }

    void playLive(
            LiveCatalog.Source source, LiveCatalog.Channel channel, LiveCatalog.Stream stream) {
        LiveController.playLive(this, source, channel, stream);
    }

    boolean isLive() {
        return LiveController.isLive(this);
    }

    boolean isCast() {
        return playbackControls != null
                && playbackControls.site != null
                && "cast".equals(playbackControls.site.key);
    }

    void castScreen() {}

    private volatile int castServiceEpoch;
    private boolean castServiceStarting;

    synchronized void syncCastService() {
        if (!isTvDevice()
                || privateMode
                || prefs == null
                || !prefs.getBoolean(Prefs.CAST_ENABLED, true)) {
            castServiceStarting = false;
            castServiceEpoch++;
            stopCastService();
            return;
        }
        if ((castService != null && !castService.closed) || castServiceStarting) return;
        castServiceStarting = true;
        final int epoch = ++castServiceEpoch;
        worker.execute(
                () -> {
                    CastService started = null;
                    try {
                        started = CastService.startForActivity(this, null);
                    } catch (Throwable ignored) {
                    }
                    final CastService ready = started;
                    synchronized (MainActivity.this) {
                        if (epoch == castServiceEpoch) {
                            castServiceStarting = false;
                        }
                        if (epoch != castServiceEpoch
                                || isFinishing()
                                || isDestroyed()
                                || privateMode
                                || prefs == null
                                || !prefs.getBoolean(Prefs.CAST_ENABLED, true)) {
                            if (ready != null) ready.close();
                            return;
                        }
                        if (castService != null && castService != ready) {
                            castService.close();
                        }
                        castService = ready;
                    }
                });
    }

    synchronized void stopCastService() {
        castServiceStarting = false;
        if (castService != null) {
            castService.close();
            castService = null;
        }
    }

    private volatile int spiderGatewayEpoch;
    private boolean spiderGatewayStarting;

    synchronized void syncSpiderGateway() {
        if (privateMode
                || prefs == null
                || !prefs.getBoolean(Prefs.SPIDER_GATEWAY_ENABLED, false)) {
            spiderGatewayStarting = false;
            spiderGatewayEpoch++;
            stopSpiderGateway();
            return;
        }
        if ((spiderGateway != null && !spiderGateway.closed) || spiderGatewayStarting) return;
        spiderGatewayStarting = true;
        final int epoch = ++spiderGatewayEpoch;
        worker.execute(
                () -> {
                    SpiderGatewayServer started = null;
                    try {
                        started = SpiderGatewayServer.startForActivity(this, null);
                    } catch (Throwable err) {
                        AppLog.w("MainActivity", "spider gateway start failed", err);
                    }
                    final SpiderGatewayServer ready = started;
                    synchronized (MainActivity.this) {
                        if (epoch == spiderGatewayEpoch) {
                            spiderGatewayStarting = false;
                        }
                        if (epoch != spiderGatewayEpoch
                                || isFinishing()
                                || isDestroyed()
                                || privateMode
                                || prefs == null
                                || !prefs.getBoolean(Prefs.SPIDER_GATEWAY_ENABLED, false)) {
                            if (ready != null) ready.close();
                            return;
                        }
                        if (spiderGateway != null && spiderGateway != ready) {
                            spiderGateway.close();
                        }
                        spiderGateway = ready;
                    }
                });
    }

    synchronized void restartSpiderGateway() {
        spiderGatewayStarting = false;
        spiderGatewayEpoch++;
        stopSpiderGateway();
        syncSpiderGateway();
    }

    synchronized void stopSpiderGateway() {
        spiderGatewayStarting = false;
        if (spiderGateway != null) {
            spiderGateway.close();
            spiderGateway = null;
        }
    }

    boolean liveStep(int direction) {
        return LiveController.liveStep(this, direction);
    }

    void chooseLiveChannel() {
        LiveController.chooseLiveChannel(this);
    }

    void chooseLiveStream() {
        LiveController.chooseLiveStream(this);
    }

    void clearLiveNumber() {
        LiveController.clearLiveNumber(this);
    }

    void commitLiveNumber() {
        LiveController.commitLiveNumber(this);
    }

    boolean liveKey(KeyEvent event) {
        return LiveController.liveKey(this, event);
    }

    void globalSearchDialog() {
        openSearch("");
    }

    void openSearch(String initial) {
        if (!isTvDevice()) {
            MobileShell.openSearchTab(this, initial);
            return;
        }
        if (config == null) {
            importDialog();
            return;
        }
        GlobalSearchScreen screen = new GlobalSearchScreen(this, initial);
        open(
                new Screen(
                        () -> {
                            screen.show();
                            searchScreen = screen;
                        }),
                true);
    }

    void crossSearch(String keyword) {
        openSearch(keyword);
    }

    void minePage() {
        new FavoritesScreen(this).show();
    }

    void stopMagnet() {
        PlaybackController.stopMagnet(this);
    }

    void stopWeb() {
        PlaybackController.stopWeb(this);
    }

    void resolvePlayer(Cms.Site s, Cms.Video v, Cms.Line line, Cms.Episode ep) {
        PlaybackController.resolvePlayer(this, s, v, line, ep);
    }

    void clearPlaybackLoading() {
        PlaybackController.clearPlaybackLoading(this);
    }

    void openPlayer(Cms.Site s, Cms.Video v, Cms.Episode e) {
        PlaybackController.openPlayer(this, s, v, e);
    }

    void playerPage(Cms.Site s, Cms.Video v, Cms.Episode ep) {
        PlaybackController.playerPage(this, s, v, ep);
    }

    void changeEpisode(
            Cms.Site site, Cms.Video video, Cms.Line line, Cms.Episode episode, int position) {
        PlaybackController.changeEpisode(this, site, video, line, episode, position);
    }

    void leavePlayback() {
        resumePlayerAfterSubtitlePick = false;
        pendingResumeAfterSubtitlePickTicket = -1;
        pendingResumeAfterSubtitlePickUntilMs = 0L;
        PlaybackController.leavePlayback(this);
    }

    void showControls(boolean visible) {
        PlaybackController.showControls(this, visible);
    }

    void scheduleHide() {
        PlaybackController.scheduleHide(this);
    }

    String time(int ms) {
        return PlaybackController.formatTime(ms);
    }

    void togglePlayback() {
        PlaybackController.togglePlayback(this);
    }

    void beginSeek(int direction) {
        PlaybackController.beginSeek(this, direction);
    }

    void previewSeek() {
        PlaybackController.previewSeek(this);
    }

    void finishSeek(boolean commit) {
        PlaybackController.finishSeek(this, commit);
    }

    static final String STARTUP_BOOT_GUARD_FILE = "startup_boot_guard_v1";

    static boolean shouldPrewarmSiteOnStartup(Cms.Site s) {
        return s != null && (s.supported() || HttpT4Engine.eligible(s));
    }

    static int recordStartupBootGuard(File cacheDir) {
        if (cacheDir == null) return 0;
        File guard = new File(cacheDir, STARTUP_BOOT_GUARD_FILE);
        int prior = 0;
        if (guard.isFile()) {
            try (InputStream in = new FileInputStream(guard)) {
                int b = in.read();
                if (b >= '1' && b <= '9') prior = b - '0';
                else prior = 1;
            } catch (Throwable ignored) {
                prior = 1;
            }
        }
        int next = Math.min(9, prior + 1);
        try {
            if (!cacheDir.exists()) cacheDir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(guard)) {
                out.write('0' + next);
                out.flush();
            }
        } catch (Throwable ignored) {
        }
        return prior;
    }

    static void clearStartupBootGuard(File cacheDir) {
        if (cacheDir == null) return;
        try {
            File guard = new File(cacheDir, STARTUP_BOOT_GUARD_FILE);
            if (guard.exists()) guard.delete();
        } catch (Throwable ignored) {
        }
    }

    static void purgeVolatileCrashCaches(File cacheDir) {
        if (cacheDir == null || !cacheDir.isDirectory()) return;
        try {
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File f : entries) {
                String name = f.getName();
                if ("home_snap_v1".equals(name)
                        || "detail_v1".equals(name)
                        || "posters_v2".equals(name)
                        || "tv_curated_home_v1.json".equals(name)
                        || name.startsWith("tv_wide_v5_")
                        || name.startsWith("mob_hd_poster_v4_")) {
                    deleteRecursivelyQuiet(f);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursivelyQuiet(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursivelyQuiet(child);
            }
        }
        try {
            target.delete();
        } catch (Throwable ignored) {
        }
    }

    static final int EXIT_REASON_UNKNOWN = 0;
    static final int EXIT_REASON_SIGNALED = 2;
    static final int EXIT_STATUS_UNKNOWN = 0;

    /**
     * Fatal POSIX crash signals (SIGILL=4, SIGTRAP=5, SIGABRT=6, SIGBUS=7, SIGFPE=8, SIGSEGV=11,
     * SIGSYS=31). Explicitly excludes SIGKILL(9) and SIGTERM(15), because Android 11+ devices often
     * report low-memory kills as {@code REASON_SIGNALED(2)} with {@code status=SIGKILL(9)}.
     */
    static boolean isFatalCrashSignal(int signalStatus) {
        return signalStatus == 4
                || signalStatus == 5
                || signalStatus == 6
                || signalStatus == 7
                || signalStatus == 8
                || signalStatus == 11
                || signalStatus == 31;
    }

    static boolean isAttributableCrashExitReason(int reason) {
        return isAttributableCrashExitReason(reason, EXIT_STATUS_UNKNOWN);
    }

    static boolean isAttributableCrashExitReason(int reason, int status) {
        // ApplicationExitInfo: REASON_CRASH(4), REASON_CRASH_NATIVE(5), REASON_ANR(6) are always
        // attributable. REASON_SIGNALED(2) is ONLY attributable when accompanied by a fatal crash
        // signal (never bare REASON_SIGNALED or SIGKILL=9, which Android reports for LMK kills).
        if (reason == 4 || reason == 5 || reason == 6) {
            return true;
        }
        return reason == EXIT_REASON_SIGNALED && isFatalCrashSignal(status);
    }

    /**
     * Determines whether a leftover {@link Prefs#LOADING_SITE} marker has explicit crash evidence
     * from {@code ApplicationExitInfo} (API 30+ {@code REASON_CRASH / CRASH_NATIVE / ANR}, or
     * {@code REASON_SIGNALED} with a fatal crash signal). Bare {@code REASON_SIGNALED(2)}, {@code
     * SIGKILL(9)}, benign OS reclaims, and API 23–29 {@link #EXIT_REASON_UNKNOWN} return {@code
     * false} so healthy sites are preserved unless explicit crash evidence was recorded via {@link
     * Prefs#CONFIRMED_CRASH_SITE}.
     */
    static boolean shouldTreatLoadingSiteAsCrash(String loadingSite, int lastExitReason) {
        return shouldTreatLoadingSiteAsCrash(loadingSite, "", lastExitReason, EXIT_STATUS_UNKNOWN);
    }

    /**
     * Evaluates crash attribution using both explicit uncaught-crash evidence ({@link
     * Prefs#CONFIRMED_CRASH_SITE}, available on all Android versions including API 23–29) and API
     * 30+ {@code ApplicationExitInfo} crash exit reasons.
     */
    static boolean shouldTreatLoadingSiteAsCrash(
            String loadingSite, String confirmedCrashSite, int lastExitReason) {
        return shouldTreatLoadingSiteAsCrash(
                loadingSite, confirmedCrashSite, lastExitReason, EXIT_STATUS_UNKNOWN);
    }

    static boolean shouldTreatLoadingSiteAsCrash(
            String loadingSite, String confirmedCrashSite, int lastExitReason, int lastExitStatus) {
        if (confirmedCrashSite != null && !confirmedCrashSite.trim().isEmpty()) {
            return true;
        }
        if (loadingSite == null || loadingSite.trim().isEmpty()) {
            return false;
        }
        return isAttributableCrashExitReason(lastExitReason, lastExitStatus);
    }

    private int[] queryLastProcessExitInfo() {
        if (android.os.Build.VERSION.SDK_INT < 30) {
            return new int[] {EXIT_REASON_UNKNOWN, EXIT_STATUS_UNKNOWN};
        }
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return new int[] {EXIT_REASON_UNKNOWN, EXIT_STATUS_UNKNOWN};
            List<android.app.ApplicationExitInfo> reasons =
                    am.getHistoricalProcessExitReasons(getPackageName(), 0, 1);
            if (reasons != null && !reasons.isEmpty() && reasons.get(0) != null) {
                android.app.ApplicationExitInfo info = reasons.get(0);
                return new int[] {info.getReason(), info.getStatus()};
            }
        } catch (Throwable ignored) {
        }
        return new int[] {EXIT_REASON_UNKNOWN, EXIT_STATUS_UNKNOWN};
    }

    /**
     * Clears crash markers and removes ONLY the specific site that matches the attributed fault
     * evidence ({@link Prefs#CONFIRMED_CRASH_SITE} or {@link Prefs#LOADING_SITE}). Separately
     * checks {@link Prefs#SELECTED_SITE} and {@link Prefs#PREFERRED_SITE} so a fault on site A (or
     * an unattributed boot interruption with empty fault markers) NEVER wipes a healthy site B.
     */
    static void clearRecoveredCrashSite(SharedPreferences prefs) {
        if (prefs == null) return;
        String confirmed = prefs.getString(Prefs.CONFIRMED_CRASH_SITE, "");
        String loading = prefs.getString(Prefs.LOADING_SITE, "");
        String badKey =
                confirmed != null && !confirmed.trim().isEmpty()
                        ? confirmed.trim()
                        : (loading != null ? loading.trim() : "");
        String selected = prefs.getString(Prefs.SELECTED_SITE, "");
        String preferred = prefs.getString(Prefs.PREFERRED_SITE, "");
        SharedPreferences.Editor editor =
                prefs.edit()
                        .putString(Prefs.LOADING_SITE, "")
                        .putString(Prefs.CONFIRMED_CRASH_SITE, "");
        if (!badKey.isEmpty()) {
            if (selected == null || selected.isEmpty() || badKey.equals(selected)) {
                editor.putString(Prefs.SELECTED_SITE, "");
                editor.putString(Prefs.RECOVERED_SKIP_SITE, badKey);
            }
            if (preferred != null
                    && !preferred.isEmpty()
                    && (preferred.equals(badKey) || preferred.startsWith(badKey + "\n"))) {
                editor.putString(Prefs.PREFERRED_SITE, "");
            }
        }
        editor.commit();
    }

    /**
     * Targeted cleanup for legacy private search & watch-history entries written by earlier mobile
     * candidates. Preserves private subscriptions, selected site, favorites, and all public
     * preferences untouched.
     */
    static boolean cleanupLegacyPrivateHistory(SharedPreferences privatePrefs) {
        if (privatePrefs == null) return false;
        boolean hasLegacy =
                privatePrefs.contains(Prefs.GLOBAL_SEARCH_HISTORY)
                        || privatePrefs.contains(Prefs.WATCH_HISTORY)
                        || privatePrefs.contains(WatchHistory.CORRUPTED_PREF);
        if (!hasLegacy) return false;
        privatePrefs
                .edit()
                .remove(Prefs.GLOBAL_SEARCH_HISTORY)
                .remove(Prefs.WATCH_HISTORY)
                .remove(WatchHistory.CORRUPTED_PREF)
                .apply();
        return true;
    }

    WatchHistory.Persistence historyPersistence() {
        if (privateMode) {
            return new WatchHistory.Persistence() {
                @Override
                public String readRaw() {
                    return "[]";
                }

                @Override
                public boolean readCorruptedPref() {
                    return false;
                }

                @Override
                public void writeState(String historyJson, boolean corrupted) {
                    // Private mode never persists watch history to disk.
                }
            };
        }
        final SharedPreferences targetPrefs = prefs;
        return new WatchHistory.Persistence() {
            @Override
            public String readRaw() {
                return targetPrefs == null
                        ? "[]"
                        : targetPrefs.getString(Prefs.WATCH_HISTORY, "[]");
            }

            @Override
            public boolean readCorruptedPref() {
                return targetPrefs != null
                        && targetPrefs.getBoolean(WatchHistory.CORRUPTED_PREF, false);
            }

            @Override
            public void writeState(String historyJson, boolean corrupted) {
                if (targetPrefs == null) return;
                targetPrefs
                        .edit()
                        .putString(Prefs.WATCH_HISTORY, historyJson)
                        .putBoolean(WatchHistory.CORRUPTED_PREF, corrupted)
                        .apply();
            }
        };
    }

    private static final class CachedWatchHistory {
        final SharedPreferences prefsRef;
        final String raw;
        final long rev;
        final java.util.List<WatchHistory.Entry> entries;

        CachedWatchHistory(
                SharedPreferences prefsRef,
                String raw,
                long rev,
                java.util.List<WatchHistory.Entry> entries) {
            this.prefsRef = prefsRef;
            this.raw = raw;
            this.rev = rev;
            this.entries = entries;
        }
    }

    private static final class CachedCollapsedHistory {
        final SharedPreferences prefsRef;
        final long rev;
        final Cms.Config configRef;
        final int sitesCount;
        final boolean mergeAcrossSources;
        final java.util.List<WatchHistory.Entry> entries;

        CachedCollapsedHistory(
                SharedPreferences prefsRef,
                long rev,
                Cms.Config configRef,
                int sitesCount,
                boolean mergeAcrossSources,
                java.util.List<WatchHistory.Entry> entries) {
            this.prefsRef = prefsRef;
            this.rev = rev;
            this.configRef = configRef;
            this.sitesCount = sitesCount;
            this.mergeAcrossSources = mergeAcrossSources;
            this.entries = entries;
        }
    }

    private volatile CachedWatchHistory cachedWatchHistory;
    private volatile CachedCollapsedHistory cachedCollapsedHistory;

    java.util.List<WatchHistory.Entry> collapsedWatchHistory(boolean mergeAcrossSources) {
        if (privateMode) return java.util.Collections.emptyList();
        final SharedPreferences curPrefs = prefs;
        if (curPrefs == null) return java.util.Collections.emptyList();
        final long rev = WatchHistory.revision();
        final Cms.Config curCfg = config;
        final java.util.List<Cms.Site> sites = curCfg != null ? curCfg.sites : null;
        final int sitesCount = sites != null ? sites.size() : 0;
        CachedCollapsedHistory snap = cachedCollapsedHistory;
        if (snap != null
                && snap.prefsRef == curPrefs
                && snap.rev == rev
                && snap.configRef == curCfg
                && snap.sitesCount == sitesCount
                && snap.mergeAcrossSources == mergeAcrossSources) {
            return snap.entries;
        }
        java.util.List<WatchHistory.Entry> raw = watchHistory();
        java.util.List<WatchHistory.Entry> collapsed =
                mergeAcrossSources
                        ? CrossSourceHistoryMerger.collapseForDisplay(raw, sites, true)
                        : WatchHistory.collapseCrossDeviceDuplicates(raw, sites);
        java.util.List<WatchHistory.Entry> frozen =
                java.util.Collections.unmodifiableList(new java.util.ArrayList<>(collapsed));
        cachedCollapsedHistory =
                new CachedCollapsedHistory(
                        curPrefs, rev, curCfg, sitesCount, mergeAcrossSources, frozen);
        return frozen;
    }

    java.util.List<WatchHistory.Entry> watchHistory() {
        if (privateMode) return java.util.Collections.emptyList();
        final SharedPreferences curPrefs = prefs;
        if (curPrefs == null) return java.util.Collections.emptyList();
        boolean prefCorrupted = curPrefs.getBoolean(WatchHistory.CORRUPTED_PREF, false);
        if (prefCorrupted) {
            WatchHistory.setCorrupted(true);
        }
        String raw = curPrefs.getString(Prefs.WATCH_HISTORY, "[]");
        long rev = WatchHistory.revision();
        CachedWatchHistory snap = cachedWatchHistory;
        if (!prefCorrupted
                && !WatchHistory.historyCorrupted
                && snap != null
                && snap.prefsRef == curPrefs
                && rev == snap.rev
                && Objects.equals(raw, snap.raw)) {
            java.util.List<WatchHistory.Entry> copy =
                    new java.util.ArrayList<>(snap.entries.size());
            for (int i = 0; i < snap.entries.size(); i++) {
                copy.add(WatchHistory.cloneEntry(snap.entries.get(i)));
            }
            return copy;
        }
        java.util.List<WatchHistory.Entry> parsed =
                WatchHistory.read(
                        raw,
                        (key, corruptedRaw) -> {
                            if (!curPrefs.getBoolean(WatchHistory.CORRUPTED_PREF, false)) {
                                curPrefs.edit()
                                        .putString(key, corruptedRaw)
                                        .putBoolean(WatchHistory.CORRUPTED_PREF, true)
                                        .apply();
                            }
                        });
        if (!WatchHistory.historyCorrupted
                && !curPrefs.getBoolean(WatchHistory.CORRUPTED_PREF, false)) {
            java.util.List<WatchHistory.Entry> stored = new java.util.ArrayList<>(parsed.size());
            for (int i = 0; i < parsed.size(); i++) {
                stored.add(WatchHistory.cloneEntry(parsed.get(i)));
            }
            cachedWatchHistory =
                    new CachedWatchHistory(
                            curPrefs, raw, rev, java.util.Collections.unmodifiableList(stored));
        } else {
            cachedWatchHistory = null;
        }
        return parsed;
    }

    void clearWatchHistory() {
        clearWatchHistory(null);
    }

    void clearWatchHistory(final Runnable onUiComplete) {
        WatchHistory.setCorrupted(false);
        WatchHistory.enqueueClear(
                historyPersistence(),
                onUiComplete == null
                        ? null
                        : () ->
                                ui.post(
                                        () -> {
                                            if (!isFinishing() && !isDestroyed()) {
                                                onUiComplete.run();
                                            }
                                        }));
    }

    boolean overwriteWatchHistory(String validJson) {
        String validated = WatchHistory.validateBackupJson(validJson);
        if (validated == null) return false;
        WatchHistory.enqueueBackupRestore(historyPersistence(), validated, null);
        return true;
    }

    void savePlaybackHistory(boolean force) {
        PlaybackController.savePlaybackHistory(this, force);
    }

    String historyLabel(WatchHistory.Entry e) {
        return CatalogScreen.historyLabel(e);
    }

    void resumeHistory(WatchHistory.Entry e) {
        CatalogScreen.resumeHistory(this, e);
    }

    void playBookmark(Cms.Site site, Cms.Video video, WatchHistory.Entry bookmark) {
        CatalogScreen.playBookmark(this, site, video, bookmark);
    }

    void historyPage() {
        CatalogScreen.historyPage(this);
    }

    void releasePlayer() {
        PlaybackController.releasePlayer(this);
    }

    void smoothHomeScroll(int y) {
        if (scroll instanceof TvScrollView) ((TvScrollView) scroll).moveTo(y);
        else if (reduced) scroll.scrollTo(0, y);
        else scroll.smoothScrollTo(0, y);
    }

    void jumpHomeTop() {
        if (current == null || !current.home || scroll == null) return;
        View target = current.retainedHome == null ? null : current.retainedHome.topTarget();
        if (target == null) target = root.findViewWithTag("home-history:0");
        if (target == null) target = root.findViewWithTag("home-tab:0");
        if (target == null) target = root.findViewWithTag("source-switcher");
        if (target == null) target = root.findViewWithTag("primary");
        if (target != null && target.isShown() && target.isFocusable() && target.isEnabled()) {
            target.requestFocus();
            current.focus = String.valueOf(target.getTag());
        }
        current.scroll = 0;
        smoothHomeScroll(0);
    }

    static boolean isMenuShortPress(int action, boolean canceled, int flags) {
        if (action != KeyEvent.ACTION_UP) return false;
        // Xiaomi MiTV firmware re-injects short-press KEYCODE_MENU with internal flag 0x7531
        // (30001), whose bits overlap KeyEvent.FLAG_CANCELED (0x20) despite being a valid tap.
        boolean mitvSynthetic = (flags & 0x7531) == 0x7531;
        return !canceled || mitvSynthetic;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (introSkipKey && event.getAction() == KeyEvent.ACTION_UP) {
            introSkipKey = false;
            return true;
        }
        if (startupIntro != null) {
            int key = event.getKeyCode();
            if (event.getAction() == KeyEvent.ACTION_DOWN
                    && (key == KeyEvent.KEYCODE_DPAD_CENTER
                            || key == KeyEvent.KEYCODE_ENTER
                            || key == KeyEvent.KEYCODE_BACK)) {
                introSkipKey = true;
                startupIntro.finish(true);
            }
            return true;
        }
        if (activeOnboarding != null) {
            return super.dispatchKeyEvent(event);
        }
        if (current != null && current.player && !miniMode && playerLocked) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                PlaybackController.revealLockedHint(this);
            }
            return true;
        }

        if (markerHost != null && markerHost.key(event)) return true;

        if (!isTvDevice() && shortcutScreen != current) {
            homeKeys.reset();
            shortcutScreen = current;
        }
        if (current != null && current.home) {
            int key = event.getKeyCode();
            if (key == KeyEvent.KEYCODE_MENU) {
                homeKeys.reset();
                if (isMenuShortPress(event.getAction(), event.isCanceled(), event.getFlags())) {
                    if (isTvDevice() && homeDock != null && homeDock.topMode) {
                        homeDock.focusFromMenuKey();
                    } else {
                        chooseSources();
                    }
                }
                return true;
            }
            // TV directional taps always follow focus; the legacy non-TV shortcut is unchanged.
            if (!isTvDevice() && event.getAction() == KeyEvent.ACTION_DOWN) {
                if (key == KeyEvent.KEYCODE_DPAD_UP) {
                    if (homeKeys.up(event.getEventTime(), event.getRepeatCount())) {
                        jumpHomeTop();
                        return true;
                    }
                } else homeKeys.reset();
            }
        }
        if (liveKey(event)) return true;
        View feedbackFocus = getCurrentFocus();
        if (feedbackFocus != null) FocusMotion.key(this, feedbackFocus, event.getKeyCode(), event);
        if (current != null && current.home && homeDock != null && homeDock.key(event)) return true;
        if (current != null && current.home && HomeScreen.navigationKey(this, event)) return true;
        if (PlaybackController.dispatchPlaybackKey(this, event)) return true;
        return super.dispatchKeyEvent(event);
    }

    private FrameLayout fullscreenHudRestorePending;

    private boolean shouldRestoreFullscreenHud(FrameLayout candidate, PlayerChrome chrome) {
        return candidate != null
                && candidate == root
                && chrome != null
                && chrome == playerChrome
                && current != null
                && current.player
                && !miniMode
                && !isTvDevice()
                && foreground
                && !isFinishing()
                && !isDestroyed()
                && !isInPipModeSafe();
    }

    private void restoreFullscreenHudOnWindowReturn() {
        final FrameLayout candidate = root;
        final PlayerChrome chrome = playerChrome;
        if (!shouldRestoreFullscreenHud(candidate, chrome)
                || fullscreenHudRestorePending == candidate) return;
        fullscreenHudRestorePending = candidate;
        candidate.postOnAnimation(
                () -> {
                    if (fullscreenHudRestorePending == candidate)
                        fullscreenHudRestorePending = null;
                    if (!shouldRestoreFullscreenHud(candidate, chrome) || !hasWindowFocus()) return;
                    // Unlock can leave bars in an old orientation without changing the root's
                    // bounds.
                    // Refresh insets and re-layout the existing controls without touching playback.
                    applyMobileSystemBars(true);
                    candidate.requestApplyInsets();
                    chrome.scheduleLayout();
                });
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) restoreFullscreenHudOnWindowReturn();
        if (focus
                || appDialog != null
                || (playbackControls != null && playbackControls.dialogOpen)) {
            syncAutoPip();
        }
        if (!focus) {
            if (markerHost != null) markerHost.abort();
            if (playerChrome != null) playerChrome.cancelEpisodeHoldSwitch();
            finishSeek(false);
            if (!RemoteNoticeManager.isAnyDialogShowing()) {
                PluginDialogStyler.watch(this);
            }
        }
        SourceController.onActivityFocusChanged(this, focus);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ImageLoader.trimMemory(this, level);
        ImmersivePoster.trimMemory(level);
        MobileClearLogoResolver.trimMemory(level);
        MobileHeroArtworkResolver.trimMemory(level);
        MobileMediaBadgePacks.trimMemory(level);
        MpvPlayer.trimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            SourceController.trimIdleSearchEngines(this);
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        images.evictAll();
        ImmersivePoster.trimMemory(TRIM_MEMORY_COMPLETE);
        MobileClearLogoResolver.trimMemory(TRIM_MEMORY_COMPLETE);
        MobileHeroArtworkResolver.trimMemory(TRIM_MEMORY_COMPLETE);
        MobileMediaBadgePacks.trimMemory(TRIM_MEMORY_COMPLETE);
        MpvPlayer.trimMemory(TRIM_MEMORY_COMPLETE);
        SourceController.trimIdleSearchEngines(this);
    }

    @Override
    protected void onStart() {
        super.onStart();
        activeActivity = this;
        foreground = true;
        if (windowTracker != null) windowTracker.start();
        if (player != null) player.onSurfaceVisibilityChanged(true);
        if (inlinePlayer != null) inlinePlayer.onActivityStart();
        MobileFloatingMiniPlayer.onActivityStart(this);
        if (!isTvDevice()
                && current != null
                && current.home
                && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE) {
            MobileLivePage.onPageEnter();
        }
        if (foldableTabletop != null) foldableTabletop.onResume();
        CspEngine.syncAllPluginActivities(this);
        syncCastService();
        syncSpiderGateway();
        UpdateManager.get(this)
                .listen(
                        () -> {
                            if (updateScreen != null) updateScreen.refresh();
                            MobileSettingsScreen.refreshUpdateBadges(this);
                            if (foreground
                                    && updateScreen == null
                                    && current != null
                                    && current.home
                                    && appDialog == null
                                    && UpdateManager.get(this).consumeNotice())
                                toast("发现新版，可在设置 → 软件更新查看");
                        });
        ui.removeCallbacks(automaticUpdate);
        ui.postDelayed(automaticUpdate, 4000);
    }

    private boolean lastStorageGrantedOnResume = false;
    private boolean storageResumeObserved = false;

    @Override
    protected void onResume() {
        super.onResume();
        externalActivityPending = false;
        activeActivity = this;
        foreground = true;
        resumed = true;
        RemoteNoticeManager.get(this).onActivityForeground(this);
        if (pendingResumeAfterSubtitlePickTicket >= 0) {
            int subResumeTicket = pendingResumeAfterSubtitlePickTicket;
            long subResumeDeadline = pendingResumeAfterSubtitlePickUntilMs;
            pendingResumeAfterSubtitlePickTicket = -1;
            pendingResumeAfterSubtitlePickUntilMs = 0L;
            if (SystemClock.uptimeMillis() <= subResumeDeadline
                    && subResumeTicket == generation
                    && player != null
                    && prepared) {
                SourceController.resumePlaybackAfterSubtitlePick(this, player, subResumeTicket);
            }
        }
        restoreFullscreenHudOnWindowReturn();
        if (player != null) {
            player.onSurfaceVisibilityChanged(true);
        }
        if (inlinePlayer != null) inlinePlayer.onActivityStart();
        MobileFloatingMiniPlayer.onActivityStart(this);
        if (pendingExpandFloatingOnPipResume) {
            boolean keepFloating =
                    pendingKeepFloatingOnPipExit
                            || (SystemClock.uptimeMillis() - lastLauncherKeepFloatingUptimeMs
                                    <= 2500L);
            pendingExpandFloatingOnPipResume = false;
            pendingKeepFloatingOnPipExit = false;
            if (!keepFloating && MobileFloatingMiniPlayer.isActive(this)) {
                ui.post(
                        () -> {
                            boolean stillKeep =
                                    pendingKeepFloatingOnPipExit
                                            || (SystemClock.uptimeMillis()
                                                            - lastLauncherKeepFloatingUptimeMs
                                                    <= 2500L);
                            if (!isFinishing() && !stillKeep) {
                                MobileFloatingMiniPlayer.expandToOrigin(MainActivity.this);
                            }
                        });
            }
        } else if (!isInPipModeSafe()) {
            pendingKeepFloatingOnPipExit = false;
        }
        syncAutoPip();
        if (!isTvDevice()
                && current != null
                && current.home
                && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE
                && !RemoteNoticeManager.get(this).isBlockingActive()) {
            MobileLivePage.onPageEnter();
        }
        if (foldableTabletop != null) foldableTabletop.onResume();
        CspEngine.syncAllPluginActivities(this);
        PersonalNetdiskBrowser.onActivityResumed();
        AiAuthManager.notifyActivityResumed();
        syncCastService();
        syncSpiderGateway();
        boolean curStorageGranted = hasFullStoragePermission();
        boolean storageJustGranted =
                storageResumeObserved && !lastStorageGrantedOnResume && curStorageGranted;
        storageResumeObserved = true;
        lastStorageGrantedOnResume = curStorageGranted;
        if (storageJustGranted) {
            CspEngine.prepareHostStorage(getApplication());
            AccountPanel.refreshActivePage();
            if (!privateMode && NetdiskCookieSync.countConfiguredDrives(this) > 0) {
                NetdiskCookieSync.syncAllSourcesAsync(this, false, null);
            }
        }
        if (!isTvDevice() && config != null) {
            final Cms.Config snap = config;
            worker.execute(() -> ConfigCenterBridge.syncAll(this, snap, true, false, false));
            if (!privateMode && !storageJustGranted) {
                NetdiskCookieSync.syncIfActiveConfigNeedsGrantAsync(this);
            }
        }
        if (layoutReady && !privateMode) {
            SourceController.runDailyAutoUpdateIfNeeded(this, false);
        }
        if (!isTvDevice() && getResources() != null && getResources().getConfiguration() != null) {
            int nextNight =
                    getResources().getConfiguration().uiMode
                            & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            if (lastUiModeNight != -1
                    && nextNight != lastUiModeNight
                    && mobilePrefs().getInt(Prefs.THEME_MODE, MobileTheme.MODE_SYSTEM)
                            == MobileTheme.MODE_SYSTEM) {
                lastUiModeNight = nextNight;
                applyMobileThemeNow();
            } else {
                lastUiModeNight = nextNight;
            }
        }
    }

    private boolean externalActivityPending;
    private Boolean autoPipArmed = Boolean.FALSE;
    private android.util.Rational lastAutoPipRatio;
    private android.graphics.Rect lastAutoPipRect;

    // Includes chooser, account login and settings launches; these are not Home gestures.
    @Override
    public void startActivityForResult(Intent intent, int requestCode, Bundle options) {
        externalActivityPending = true;
        syncAutoPip();
        try {
            super.startActivityForResult(intent, requestCode, options);
        } catch (RuntimeException failure) {
            externalActivityPending = false;
            syncAutoPip();
            throw failure;
        }
    }

    boolean isInPipModeSafe() {
        if (Build.VERSION.SDK_INT < 24) return false;
        try {
            return isInPictureInPictureMode();
        } catch (LinkageError ignored) {
            return false;
        }
    }

    private boolean canAutoPip() {
        if (Build.VERSION.SDK_INT < 26
                || current == null
                || !foreground
                || isFinishing()
                || isDestroyed()
                || isInPipModeSafe()) return false;
        boolean enabled = mobilePrefs().getBoolean(Prefs.AUTO_PIP, true);
        if (!enabled) return false;
        boolean active;
        try {
            active = current.player && prepared && player != null && playing;
            if (!active && current.mobileDetail && inlinePlayer != null) {
                active = inlinePlayer.isActiveForPip();
            }
            if (!active) {
                active = MobileFloatingMiniPlayer.isActiveForPip(this);
            }
            if (!active && current.home && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE) {
                active = MobileLivePage.isActiveForPip(this);
            }
        } catch (IllegalStateException unavailable) {
            return false;
        }
        return MobilePlaybackPolicy.autoPip(
                Build.VERSION.SDK_INT,
                enabled,
                active,
                privateMode
                        || switchingPrivacy
                        || externalActivityPending
                        || (appDialog != null && appDialog.isShowing())
                        || AppDialog.hasActiveDialog(this)
                        || (sourceDialog != null && sourceDialog.isShowing())
                        || (accountDialog != null && accountDialog.isShowing())
                        || MobileBottomSheet.hasActiveDialog(this)
                        || (playbackControls != null && playbackControls.dialogOpen)
                        || playbackLoading != null);
    }

    void syncAutoPip() {
        if (Build.VERSION.SDK_INT < 31 || isInPipModeSafe()) return;
        boolean enable = canAutoPip();
        android.util.Rational ratio = enable ? resolvePipAspectRatio() : null;
        android.graphics.Rect rect =
                enable ? sanitizePipSourceRectHint(resolvePipSourceRectHint()) : null;
        if (autoPipArmed != null
                && enable == autoPipArmed
                && java.util.Objects.equals(ratio, lastAutoPipRatio)
                && java.util.Objects.equals(rect, lastAutoPipRect)) {
            return;
        }
        android.util.Rational paramRatio = ratio != null ? ratio : resolvePipAspectRatio();
        try {
            try {
                setPictureInPictureParams(buildPipParams(paramRatio, rect, enable).build());
            } catch (IllegalArgumentException badHint) {
                if (rect == null) throw badHint;
                rect = null;
                setPictureInPictureParams(buildPipParams(paramRatio, null, enable).build());
            }
            autoPipArmed = enable;
            lastAutoPipRatio = ratio;
            lastAutoPipRect = rect != null ? new android.graphics.Rect(rect) : null;
        } catch (IllegalStateException
                | IllegalArgumentException
                | UnsupportedOperationException
                | SecurityException unsupported) {
            // Unsupported device or PiP disabled by the system. Never override background audio.
        }
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (!isInPipModeSafe()
                && MobilePlaybackPolicy.enterOnLeave(Build.VERSION.SDK_INT, canAutoPip())) {
            enterAppPip();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(
            boolean inPip, android.content.res.Configuration config) {
        super.onPictureInPictureModeChanged(inPip, config);
        if (inPip) {
            pendingShrinkOnPipExit = false;
            pendingOpenDownloadsOnPipExit = false;
            pendingKeepFloatingOnPipExit = false;
            pendingExpandFloatingOnPipResume = false;
            lastLauncherKeepFloatingUptimeMs = -10_000L;
            int snapW = usableWidth > 0 ? usableWidth : (root != null ? root.getWidth() : 0);
            int snapH = usableHeight > 0 ? usableHeight : (root != null ? root.getHeight() : 0);
            if (snapW > 0 && snapH > 0) {
                prePipRootW = snapW;
                prePipRootH = snapH;
            }
            MobileDownloadNotifier.dismissActiveBanner();
            TouchPlayerGesture.followSystemBrightness(this);
            if (current != null && current.player && prepared && player != null) {
                activePipOwner = PIP_OWNER_FULLSCREEN;
            } else if (current != null
                    && current.mobileDetail
                    && inlinePlayer != null
                    && inlinePlayer.isActiveForPip()) {
                activePipOwner = PIP_OWNER_INLINE;
                MobileDetailScreen.setSystemPipMode(this, true);
                inlinePlayer.setSystemPipMode(true);
            } else if (MobileFloatingMiniPlayer.isActiveForPip(this)) {
                activePipOwner = PIP_OWNER_FLOATING;
                MobileFloatingMiniPlayer.setSystemPipMode(this, true);
            } else if (current != null
                    && current.home
                    && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE
                    && MobileLivePage.isActiveForPip(this)) {
                activePipOwner = PIP_OWNER_LIVE;
                if (mobileShell != null) mobileShell.setSystemPipMode(true);
                MobileLivePage.setSystemPipMode(this, true);
            } else {
                activePipOwner = PIP_OWNER_NONE;
            }
            if (playerChrome != null) showControls(false);
        } else {
            final int exitedPipOwner = activePipOwner;
            activePipOwner = PIP_OWNER_NONE;
            lastSystemPipExitUptimeMs = SystemClock.uptimeMillis();
            MobileDetailScreen.setSystemPipMode(this, false);
            if (inlinePlayer != null) {
                inlinePlayer.setSystemPipMode(false);
            }
            MobileLivePage.setSystemPipMode(this, false);
            if (mobileShell != null) {
                mobileShell.setSystemPipMode(false);
            }
            if (exitedPipOwner == PIP_OWNER_FLOATING) {
                MobileFloatingMiniPlayer.setSystemPipMode(this, false);
            }
            // Manual entry and platform restoration can replace the last published parameters.
            autoPipArmed = null;
            lastAutoPipRatio = null;
            lastAutoPipRect = null;
            syncAutoPip();
            if (!foreground) {
                pendingShrinkOnPipExit = false;
                pendingOpenDownloadsOnPipExit = false;
                pendingKeepFloatingOnPipExit = false;
                pendingExpandFloatingOnPipResume = false;
                boolean keepBgPlay = mobilePrefs().getBoolean(Prefs.BACKGROUND_PLAY, false);
                if (!keepBgPlay) {
                    if (inlinePlayer != null) {
                        inlinePlayer.onActivityStop(false);
                    }
                    MobileFloatingMiniPlayer.onSystemPipDismissed(this);
                    if (!isTvDevice()) {
                        MobileLivePage.onPageExit();
                    }
                    if (player != null) {
                        try {
                            player.pause();
                            playing = false;
                            if (embyReporter != null) {
                                embyReporter.update(player.getCurrentPosition(), true);
                            }
                            if (playStatus != null) playStatus.setText("已暂停");
                        } catch (Exception ignored) {
                        }
                    }
                } else if (player != null) {
                    player.onSurfaceVisibilityChanged(false);
                }
            } else if (pendingShrinkOnPipExit) {
                final boolean openDl = pendingOpenDownloadsOnPipExit;
                pendingShrinkOnPipExit = false;
                pendingOpenDownloadsOnPipExit = false;
                pendingKeepFloatingOnPipExit = false;
                pendingExpandFloatingOnPipResume = false;
                ui.post(
                        () -> {
                            if (isFinishing()) return;
                            if (openDl) {
                                navigateToOfflineDownloads();
                            } else if (current != null && current.player) {
                                PlaybackController.shrinkToFloatingMiniPlayer(MainActivity.this);
                            }
                        });
            } else if (exitedPipOwner == PIP_OWNER_FLOATING
                    && MobileFloatingMiniPlayer.isActive(this)) {
                boolean keepFloating =
                        pendingKeepFloatingOnPipExit
                                || (SystemClock.uptimeMillis() - lastLauncherKeepFloatingUptimeMs
                                        <= 2500L);
                pendingKeepFloatingOnPipExit = false;
                if (!keepFloating) {
                    if (resumed) {
                        ui.post(
                                () -> {
                                    boolean stillKeep =
                                            pendingKeepFloatingOnPipExit
                                                    || (SystemClock.uptimeMillis()
                                                                    - lastLauncherKeepFloatingUptimeMs
                                                            <= 2500L);
                                    if (!isFinishing() && !stillKeep) {
                                        MobileFloatingMiniPlayer.expandToOrigin(MainActivity.this);
                                    }
                                });
                    } else {
                        pendingExpandFloatingOnPipResume = true;
                    }
                }
            } else {
                pendingKeepFloatingOnPipExit = false;
            }
            if (foreground) {
                ui.postDelayed(this::syncRootDimensions, 180L);
                ui.postDelayed(this::syncRootDimensions, 420L);
            }
        }
        if (playbackControls != null && playbackControls.danmaku != null) {
            playbackControls.danmaku.setPipMode(inPip);
        }
        if (mobilePlayerOverlay != null) {
            mobilePlayerOverlay.setPipMode(inPip);
        }
        if (playerChrome != null) {
            playerChrome.syncClockViews();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        clearStartupBootGuard(getCacheDir());
        cancelActiveTransition();
        if (markerHost != null) markerHost.abort();
        if (playerChrome != null) playerChrome.cancelEpisodeHoldSwitch();
        savePlaybackHistory(true);
        if (inlinePlayer != null) inlinePlayer.flushHistoryProgress();
        MobileFloatingMiniPlayer.flushHistory(this);
        if (foldableTabletop != null) foldableTabletop.onPause();
        super.onPause();
    }

    @Override
    protected void onStop() {
        clearStartupBootGuard(getCacheDir());
        if (!isTvDevice()) {
            MobilePosterTransition.cancelActive(this);
        }
        cancelActiveTransition();
        PrivacySpace.cancelPrompt(this);
        if (playerChrome != null) playerChrome.cancelEpisodeHoldSwitch();
        finishSeek(false);
        if (playbackLoading != null) {
            clearPlaybackLoading();
            cancelPageRequests();
            stopWeb();
        }
        UpdateManager.get(this).listen(null);
        ui.removeCallbacks(automaticUpdate);
        if (phoneConfig != null) {
            PhoneConfigDialog session = phoneConfig;
            session.close();
            if (session.dialog != null) session.dialog.dismiss();
        }
        CrashReportDialog.closeActiveShareSession();
        TvQrInputHelper.dismissActive();
        if (searchScreen != null) {
            searchScreen.closeQrServer();
            if (searchScreen.qrDialog != null && searchScreen.qrDialog.isShowing()) {
                searchScreen.qrDialog.dismiss();
            }
        }
        stopCastService();
        clearLiveNumber();
        if (startupIntro != null) startupIntro.cancel();
        introSkipKey = false;
        savePlaybackHistory(true);
        if (isFinishing() && !privateMode && !switchingPrivacy) {
            CloudSyncDialog.pushOnExit(this);
        }
        foreground = false;
        resumed = false;
        pendingExpandFloatingOnPipResume = false;
        pendingKeepFloatingOnPipExit = false;
        syncAutoPip();
        if (windowTracker != null) windowTracker.stop();
        AiAuthManager.notifyActivityBackgrounded();
        if (!isTvDevice()) {
            MobileHomePage.clearLoadingSiteOnNormalStop(this);
        }
        if (!isChangingConfigurations()) {
            CspEngine.disarmPluginBootGuardOnCleanStop(this);
        }
        if (isFinishing()) {
            NextEpisodePreloader.resetAll();
        }
        super.onStop();
        // Android keeps an Activity STARTED while a System PiP window is visible; onStop() ONLY
        // fires when the Activity becomes invisible (PiP dismissed via X, screen locked, or
        // backgrounded without PiP). Never treat stale isInPictureInPictureMode() as keepBgPlay.
        boolean keepBgPlay = mobilePrefs().getBoolean(Prefs.BACKGROUND_PLAY, false);
        if (!isTvDevice() && (!keepBgPlay || isFinishing())) {
            MobileLivePage.onPageExit();
            MobileLivePage.releasePendingReturnHandoff();
        }
        if (inlinePlayer != null) {
            inlinePlayer.onActivityStop(keepBgPlay);
        }
        MobileFloatingMiniPlayer.onActivityStop(this, keepBgPlay);
        if (player != null) {
            player.onSurfaceVisibilityChanged(false);
        }
        if (player != null && !keepBgPlay)
            try {
                pendingResumeAfterSubtitlePickTicket = -1;
                pendingResumeAfterSubtitlePickUntilMs = 0L;
                player.pause();
                playing = false;
                if (embyReporter != null) embyReporter.update(player.getCurrentPosition(), true);
                if (playStatus != null) playStatus.setText("已暂停");
            } catch (Exception e) {
                AppLog.w("MainActivity", "pause player onStop failed", e);
            }
    }

    @Override
    protected void onDestroy() {
        destroying = true;
        RemoteNoticeManager.get(this).onActivityDestroyed(this);
        resumePlayerAfterSubtitlePick = false;
        pendingResumeAfterSubtitlePickTicket = -1;
        pendingResumeAfterSubtitlePickUntilMs = 0L;
        if (windowTracker != null) {
            windowTracker.removeListener(windowTrackerListener);
            windowTracker.destroy();
            windowTracker = null;
        }
        if (inlinePlayer != null) {
            inlinePlayer.detach();
            inlinePlayer = null;
        }
        MobileFloatingMiniPlayer.closeIfActive(this, false);
        MobileActorProfileScreen.dismissImmediately(this);
        if (!isTvDevice()) {
            MobileLivePage.onPageExit();
            MobileLivePage.releasePendingReturnHandoff();
            MobileLivePage.clearForActivity(this);
        }
        CloudSyncDialog.cancel(this);
        if (isTvDevice() && privateMode && !switchingPrivacy) VideoMarkerRepository.clearPrivate();
        if (privateMode && isFinishing() && !switchingPrivacy) {
            MobileShell.clearSearchSession();
            MobileSearchPage.resetScopeMemory();
            LiveController.clearPrivateMemoryCaches();
            if (!isTvDevice()) {
                DownloadManager.get(this).setPrivateSpaceActive(false);
            }
            VideoSkipStore.clearPrivateRecords();
            SubtitlePreferenceStore.clearPrivateRecords();
            VideoMarkerRepository.clearPrivate();
            PrivacySpace.active = false;
        }
        if (activeActivity == this) {
            if (!isTvDevice()) MobileSearchPage.invalidateSession();
            activeActivity = null;
        }
        if (!isTvDevice()) {
            MobilePosterTransition.clearSavedState(this);
            MobileDetailScreen.resetDetailSelectionState();
        }
        cancelActiveTransition();
        MobileBottomSheet.dismissAllActive(this);
        AppDialog.dismissAllActive(this);
        if (sourceDialog != null) {
            try {
                sourceDialog.dismiss();
            } catch (Throwable ignored) {
            }
            sourceDialog = null;
        }
        if (accountDialog != null) {
            try {
                accountDialog.dismiss();
            } catch (Throwable ignored) {
            }
            accountDialog = null;
        }
        MobileAuthorNotice.dismissActive();
        dismissOnboarding();
        clearPlaybackLoading();
        TvQrInputHelper.dismissActive();
        if (phoneConfig != null) phoneConfig.close();
        stopCastService();
        stopSpiderGateway();
        if (startupIntro != null) startupIntro.cancel();
        if (searchScreen != null) searchScreen.close();
        stopWeb();
        stopMagnet();
        generation++;
        LanCastMediaRelay.revokeActive();
        releasePlayer();
        if (!privateMode && !switchingPrivacy && (isFinishing() || activeActivity == null)) {
            CloudSyncDialog.pushOnExit(this);
        }
        closeEngines();
        cancelArtwork();
        cancelPageRequests();
        details.shutdownNow();
        raceCoord.shutdownNow();
        worker.shutdownNow();
        artwork.shutdownNow();
        phoneticWork.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        images.evictAll();
        ImmersivePoster.trimMemory(TRIM_MEMORY_COMPLETE);
        MobileMediaBadgePacks.clearIconCache();
        clearStartupBootGuard(getCacheDir());
        super.onDestroy();
    }

    void settings() {
        MobileRootShell.openTab(this, MobileRootShell.TAB_SETTINGS);
    }

    /**
     * Explicit offline on-device QA Intent harness (completely inert unless {@code qa_mode} extra
     * is supplied via {@code adb shell am start}). Supports posture overrides, local fixture
     * scenes, and JSON layout/continuity metric dumps with zero external network dependencies.
     */
    void handleQaHookIntent(Intent intent) {
        if (intent == null || isFinishing() || isTvDevice()) return;
        String mode = intent.getStringExtra("qa_mode");
        if (mode == null || mode.trim().isEmpty()) return;
        mode = mode.trim().toLowerCase(Locale.ROOT);
        if ("posture_override".equals(mode)) {
            applyQaPostureOverride(intent);
        } else if ("fixture_scene".equals(mode)) {
            launchQaFixtureScene(intent);
        } else if ("dump_metrics".equals(mode)) {
            dumpQaMetrics();
        }
    }

    private void applyQaPostureOverride(Intent intent) {
        if (windowTracker == null) {
            windowTracker = new MobileWindowTracker(this);
            windowTracker.addListener(windowTrackerListener);
        }
        if (intent.getBooleanExtra("qa_clear", false)) {
            qaPostureOverrideActive = false;
            if (root != null) {
                ViewGroup.LayoutParams rlp = root.getLayoutParams();
                if (rlp != null
                        && (rlp.width != ViewGroup.LayoutParams.MATCH_PARENT
                                || rlp.height != ViewGroup.LayoutParams.MATCH_PARENT)) {
                    rlp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    rlp.height = ViewGroup.LayoutParams.MATCH_PARENT;
                    root.setLayoutParams(rlp);
                }
            }
            windowTracker.clearTestOverride();
            onWindowSnapshotChanged(windowTracker.currentSnapshot());
            return;
        }
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        float curDensity = Math.max(1f, dm != null ? dm.density : 2.5f);
        float curFontScale =
                getResources().getConfiguration() != null
                        ? Math.max(0.75f, getResources().getConfiguration().fontScale)
                        : 1.0f;
        int defaultWDp = Math.max(320, Math.round(windowWidth() / curDensity));
        int defaultHDp = Math.max(320, Math.round(windowHeight() / curDensity));

        int wDp = Math.max(240, intent.getIntExtra("qa_w_dp", defaultWDp));
        int hDp = Math.max(240, intent.getIntExtra("qa_h_dp", defaultHDp));
        float density = Math.max(1f, intent.getFloatExtra("qa_density", curDensity));
        float fontScale = Math.max(0.75f, intent.getFloatExtra("qa_font_scale", curFontScale));
        int foldOrient = intent.getIntExtra("qa_fold_orient", 0);
        int defaultThickDp =
                foldOrient == MobileWindowState.FoldFeatureInfo.ORIENTATION_VERTICAL
                        ? 24
                        : (foldOrient == MobileWindowState.FoldFeatureInfo.ORIENTATION_HORIZONTAL
                                ? 16
                                : 0);
        int foldThickDp = Math.max(0, intent.getIntExtra("qa_fold_thick_dp", defaultThickDp));
        boolean separating = intent.getBooleanExtra("qa_separating", foldOrient != 0);
        boolean multiWindow = intent.getBooleanExtra("qa_multiwindow", false);
        boolean reducedMotion = intent.getBooleanExtra("qa_reduced_motion", false);
        int cutoutTopDp = Math.max(0, intent.getIntExtra("qa_cutout_top_dp", 0));
        int cutoutLeftDp = Math.max(0, intent.getIntExtra("qa_cutout_left_dp", 0));

        int wPx = Math.max(1, Math.round(wDp * density));
        int hPx = Math.max(1, Math.round(hDp * density));
        int cutTopPx = Math.round(cutoutTopDp * density);
        int cutLeftPx = Math.round(cutoutLeftDp * density);
        int sysTopPx = Math.max(statusBarHeight(), cutTopPx);
        int sysBotPx = Math.max(0, navigationBarHeight());

        MobileWindowState.FoldFeatureInfo foldInfo = MobileWindowState.FoldFeatureInfo.NONE;
        if (foldOrient == MobileWindowState.FoldFeatureInfo.ORIENTATION_VERTICAL) {
            int thickPx = Math.max(1, Math.round(foldThickDp * density));
            int left = Math.max(0, (wPx - thickPx) / 2);
            MobileWindowState.RectPx bounds =
                    new MobileWindowState.RectPx(left, 0, Math.min(wPx, left + thickPx), hPx);
            foldInfo =
                    new MobileWindowState.FoldFeatureInfo(
                            true,
                            bounds,
                            MobileWindowState.FoldFeatureInfo.ORIENTATION_VERTICAL,
                            separating
                                    ? MobileWindowState.FoldFeatureInfo.STATE_HALF_OPENED
                                    : MobileWindowState.FoldFeatureInfo.STATE_FLAT,
                            MobileWindowState.FoldFeatureInfo.TYPE_HINGE,
                            separating,
                            separating
                                    ? MobileWindowState.FoldFeatureInfo.OCCLUSION_FULL
                                    : MobileWindowState.FoldFeatureInfo.OCCLUSION_NONE);
        } else if (foldOrient == MobileWindowState.FoldFeatureInfo.ORIENTATION_HORIZONTAL) {
            int thickPx = Math.max(1, Math.round(foldThickDp * density));
            int top = Math.max(0, (hPx - thickPx) / 2);
            MobileWindowState.RectPx bounds =
                    new MobileWindowState.RectPx(0, top, wPx, Math.min(hPx, top + thickPx));
            foldInfo =
                    new MobileWindowState.FoldFeatureInfo(
                            true,
                            bounds,
                            MobileWindowState.FoldFeatureInfo.ORIENTATION_HORIZONTAL,
                            MobileWindowState.FoldFeatureInfo.STATE_HALF_OPENED,
                            MobileWindowState.FoldFeatureInfo.TYPE_HINGE,
                            separating,
                            separating
                                    ? MobileWindowState.FoldFeatureInfo.OCCLUSION_FULL
                                    : MobileWindowState.FoldFeatureInfo.OCCLUSION_NONE);
        }

        MobileWindowState.WindowSnapshot snap =
                new MobileWindowState.WindowSnapshot(
                        wPx,
                        hPx,
                        density,
                        fontScale,
                        new MobileWindowState.InsetsPx(0, sysTopPx, 0, sysBotPx),
                        new MobileWindowState.InsetsPx(cutLeftPx, cutTopPx, 0, 0),
                        null,
                        foldInfo,
                        multiWindow,
                        reducedMotion);
        qaPostureOverrideActive = true;
        if (intent.getBooleanExtra("qa_constrain_root", false) && root != null) {
            ViewGroup.LayoutParams rlp = root.getLayoutParams();
            if (rlp instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams flp = (FrameLayout.LayoutParams) rlp;
                flp.width = wPx;
                flp.height = hPx;
                flp.gravity = Gravity.CENTER;
                root.setLayoutParams(flp);
            } else if (rlp != null) {
                rlp.width = wPx;
                rlp.height = hPx;
                root.setLayoutParams(rlp);
            }
        }
        windowTracker.setTestOverride(snap);
        onWindowSnapshotChanged(snap);
    }

    private File validateQaLocalFile(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) return null;
        String trimmed = rawPath.trim();
        if (trimmed.contains("://")) return null;
        try {
            File target = new File(trimmed).getCanonicalFile();
            if (!target.isFile() || !target.canRead()) return null;
            String targetPath = target.getPath();
            File extDir = getExternalFilesDir(null);
            if (extDir != null && targetPath.startsWith(extDir.getCanonicalPath())) return target;
            File cacheDir = getCacheDir();
            if (cacheDir != null && targetPath.startsWith(cacheDir.getCanonicalPath())) {
                return target;
            }
            File tmpRoot = new File("/data/local/tmp").getCanonicalFile();
            if (targetPath.startsWith(tmpRoot.getPath())) return target;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Bitmap decodeSafeQaBitmap(String rawPath) {
        File safe = validateQaLocalFile(rawPath);
        if (safe == null) return null;
        try {
            return BitmapFactory.decodeFile(safe.getAbsolutePath());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void launchQaFixtureScene(Intent intent) {
        String title = intent.getStringExtra("qa_title");
        if (title == null || title.trim().isEmpty()) title = "Sintel";
        else title = title.trim();
        String year = intent.getStringExtra("qa_year");
        if (year == null || year.trim().isEmpty()) year = "2010";
        else year = year.trim();
        String mediaTypeRaw = intent.getStringExtra("qa_media_type");
        final String mediaType =
                (mediaTypeRaw == null || mediaTypeRaw.trim().isEmpty())
                        ? "movie"
                        : mediaTypeRaw.trim().toLowerCase(Locale.ROOT);
        boolean noLogo = intent.getBooleanExtra("qa_no_logo", false);
        boolean noBackdrop = intent.getBooleanExtra("qa_no_backdrop", false);
        String theme = intent.getStringExtra("qa_theme");
        String screenMode = intent.getStringExtra("qa_screen");
        if (screenMode == null || screenMode.trim().isEmpty()) screenMode = "detail";
        else screenMode = screenMode.trim().toLowerCase(Locale.ROOT);

        if (theme != null) {
            String t = theme.trim().toLowerCase(Locale.ROOT);
            if ("dark".equals(t)) {
                mobilePrefs().edit().putInt(Prefs.THEME_MODE, MobileTheme.MODE_DARK).apply();
            } else if ("light".equals(t)) {
                mobilePrefs().edit().putInt(Prefs.THEME_MODE, MobileTheme.MODE_LIGHT).apply();
            } else if ("system".equals(t)) {
                mobilePrefs().edit().putInt(Prefs.THEME_MODE, MobileTheme.MODE_SYSTEM).apply();
            }
        }

        Bitmap portraitBmp = decodeSafeQaBitmap(intent.getStringExtra("qa_portrait_path"));
        Bitmap backdropBmp =
                noBackdrop ? null : decodeSafeQaBitmap(intent.getStringExtra("qa_backdrop_path"));
        Bitmap logoBmp = noLogo ? null : decodeSafeQaBitmap(intent.getStringExtra("qa_logo_path"));

        String workSlug = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        if (workSlug.isEmpty()) workSlug = "work";
        String posterUri = "fixture://" + workSlug + "/portrait";

        MobileHeroArtworkResolver.clearFixtureArtwork();
        MobileHeroArtworkResolver.trimMemory(TRIM_MEMORY_COMPLETE);
        if (portraitBmp != null || backdropBmp != null) {
            MobileHeroArtworkResolver.registerFixtureArtwork(title, portraitBmp, backdropBmp);
            MobileHeroArtworkResolver.registerFixtureArtwork(posterUri, portraitBmp, backdropBmp);
        }

        if (intent.getBooleanExtra("qa_reset_diag", false)) {
            MobileClearLogoResolver.resetDiagnostics();
            MobileInlinePlayer.resetDiagnosticsForQa();
        }
        MobileClearLogoResolver.clearFixtureLogos();
        if (noLogo) {
            MobileClearLogoResolver.trimMemory(TRIM_MEMORY_COMPLETE);
        }
        if (!noLogo && logoBmp != null) {
            MobileClearLogoResolver.registerFixtureLogo(title, logoBmp, "fixture");
        }

        File safeVideoFile = validateQaLocalFile(intent.getStringExtra("qa_video_url"));
        String ep0Url =
                safeVideoFile != null
                        ? Uri.fromFile(safeVideoFile).toString()
                        : "fixture://video/ep01.mp4";

        final Cms.Site fixtureSite = new Cms.Site();
        fixtureSite.key = "qa_fixture";
        fixtureSite.name = "QA Fixture";
        fixtureSite.searchable = false;

        final Cms.Video primary = new Cms.Video();
        primary.id = "qa_fixture_1";
        primary.title = title;
        primary.year = year;
        primary.tag = mediaType;
        primary.area = "欧美";
        primary.genre = "奇幻 / 动作";
        primary.remarks = "4K HDR";
        primary.poster = posterUri;
        primary.actor = "Sintel / Scales / Shaman";
        primary.description = "离线固定素材验证影片，用于同片源跨姿态验证首页与详情页的宽屏海报延展、透明艺术字标题与内嵌播放连续性。";

        for (int lineIdx = 0; lineIdx < 2; lineIdx++) {
            Cms.Line line = new Cms.Line();
            line.name = lineIdx == 0 ? "极速主线" : "备用蓝光";
            line.rawName = line.name;
            line.lineId = "qa_line_" + lineIdx;
            for (int epIdx = 0; epIdx < 12; epIdx++) {
                Cms.Episode ep = new Cms.Episode();
                ep.name = "第" + String.format(Locale.US, "%02d", epIdx + 1) + "集";
                ep.url =
                        (lineIdx == 0 && epIdx == 0)
                                ? ep0Url
                                : ("fixture://video/l" + lineIdx + "_ep" + (epIdx + 1) + ".mp4");
                line.episodes.add(ep);
            }
            primary.lines.add(line);
        }

        if ("home".equals(screenMode)) {
            List<Cms.Video> videos = new ArrayList<>();
            videos.add(primary);
            String[] secondaryTitles = {"Tears of Steel", "Big Buck Bunny", "Cosmos Laundromat"};
            for (int i = 0; i < secondaryTitles.length; i++) {
                Cms.Video sec = new Cms.Video();
                sec.id = "qa_fixture_" + (i + 2);
                sec.title = secondaryTitles[i];
                sec.year = String.valueOf(2012 + i);
                sec.tag = "movie";
                sec.area = "欧美";
                sec.genre = "科幻 / 动画";
                sec.remarks = "1080P";
                sec.poster = posterUri;
                sec.lines.addAll(primary.lines);
                videos.add(sec);
            }
            MobileHomePage.setQaFixture(fixtureSite, videos);
            MobileRootShell.activeTab = MobileRootShell.TAB_HOME;
            Screen homeScreen =
                    new Screen(
                            () -> {
                                if (current != null) current.home = true;
                                MobileRootShell.show(this);
                            });
            homeScreen.home = true;
            open(homeScreen, false);
        } else {
            MobileHomePage.clearQaFixture();
            final boolean startInline = "detail_inline".equals(screenMode);
            Screen detailScreen =
                    new Screen(() -> MobileDetailScreen.show(this, fixtureSite, primary, primary));
            detailScreen.mobileDetail = true;
            open(detailScreen, true);
            if (startInline) {
                ui.postDelayed(
                        () -> {
                            if (isFinishing() || current != detailScreen) return;
                            MobileInlinePlayer inline = MobileDetailScreen.obtainInlinePlayer(this);
                            if (inline != null && !primary.lines.isEmpty()) {
                                Cms.Line line0 = primary.lines.get(0);
                                if (!line0.episodes.isEmpty()) {
                                    Cms.Episode ep0 = line0.episodes.get(0);
                                    if (safeVideoFile != null) {
                                        inline.startEpisode(
                                                fixtureSite,
                                                primary,
                                                line0,
                                                ep0,
                                                0,
                                                "tv".equals(mediaType),
                                                1,
                                                1,
                                                ep0,
                                                false);
                                    } else {
                                        inline.startEpisode(
                                                fixtureSite,
                                                primary,
                                                line0,
                                                ep0,
                                                0,
                                                "tv".equals(mediaType),
                                                1,
                                                1);
                                    }
                                }
                            }
                        },
                        120L);
            }
        }
    }

    private static org.json.JSONArray rectPxToJson(MobileWindowState.RectPx r) {
        org.json.JSONArray arr = new org.json.JSONArray();
        if (r == null) {
            arr.put(0);
            arr.put(0);
            arr.put(0);
            arr.put(0);
        } else {
            arr.put(r.left);
            arr.put(r.top);
            arr.put(r.right);
            arr.put(r.bottom);
        }
        return arr;
    }

    private static org.json.JSONArray rectToJson(Rect r) {
        org.json.JSONArray arr = new org.json.JSONArray();
        if (r == null) {
            arr.put(0);
            arr.put(0);
            arr.put(0);
            arr.put(0);
        } else {
            arr.put(r.left);
            arr.put(r.top);
            arr.put(r.right);
            arr.put(r.bottom);
        }
        return arr;
    }

    private static Rect viewWindowRect(View v) {
        Rect out = new Rect();
        if (v == null
                || v.getVisibility() != View.VISIBLE
                || v.getWidth() <= 0
                || v.getHeight() <= 0) {
            return out;
        }
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        out.set(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
        return out;
    }

    private static void collectMinInteractiveHeightPx(View v, int[] minHeightPxOut) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        int h = v.getHeight();
        int w = v.getWidth();
        if (v.isClickable() && w > 0 && h > 0) {
            Object tag = v.getTag();
            String tagStr = tag instanceof String ? (String) tag : "";
            // Measure interactive buttons/pills/controls (exclude full-screen slide containers and
            // tiny decorative dots)
            if (tagStr.startsWith("detail-")
                    || tagStr.startsWith("home-hero-")
                    || tagStr.startsWith("episodes-")
                    || tagStr.startsWith("episode:")
                    || v instanceof Button) {
                if (h < minHeightPxOut[0]) {
                    minHeightPxOut[0] = h;
                }
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectMinInteractiveHeightPx(vg.getChildAt(i), minHeightPxOut);
            }
        }
    }

    void dumpQaMetrics() {
        try {
            boolean isDetail = current != null && current.mobileDetail;
            MobilePostureLayout.Spec spec =
                    isDetail
                            ? MobileDetailScreen.getActiveDetailSpec()
                            : MobileHomePage.getActiveHomeSpec();
            if (spec == null && windowTracker != null) {
                spec = windowTracker.computeSpec(0, 0, 0, 0);
            }
            float density =
                    spec != null
                            ? Math.max(1f, spec.density)
                            : Math.max(1f, getResources().getDisplayMetrics().density);

            MobileArtisticTitleView titleView =
                    isDetail
                            ? MobileDetailScreen.getActiveTitleView()
                            : MobileHomePage.getActiveTitleView();
            MobileImmersiveBackdropView backdropView =
                    isDetail
                            ? MobileDetailScreen.getActiveBackdropView()
                            : MobileHomePage.getActiveBackdropView();
            View playView =
                    isDetail
                            ? MobileDetailScreen.getActivePrimaryPlayView()
                            : MobileHomePage.getActivePrimaryPlayView();

            int[] rootLoc = new int[2];
            if (root != null) {
                root.getLocationInWindow(rootLoc);
            }
            boolean showingLogo = titleView != null && titleView.isShowingClearLogo();
            Rect titleWinRect = viewWindowRect(titleView);
            if (!titleWinRect.isEmpty()) {
                titleWinRect.offset(-rootLoc[0], -rootLoc[1]);
            }
            Rect logoWinRect = new Rect();
            if (titleView != null && showingLogo) {
                Rect localLogo = titleView.getRenderedLogoBoundsInView();
                if (localLogo != null && !localLogo.isEmpty() && !titleWinRect.isEmpty()) {
                    logoWinRect.set(
                            titleWinRect.left + localLogo.left,
                            titleWinRect.top + localLogo.top,
                            titleWinRect.left + localLogo.right,
                            titleWinRect.top + localLogo.bottom);
                }
            }
            CharSequence cd = titleView != null ? titleView.getContentDescription() : "";
            boolean titleTextVisible =
                    titleView != null && titleView.getVisibility() == View.VISIBLE && !showingLogo;

            Rect playRect = viewWindowRect(playView);
            if (!playRect.isEmpty()) {
                playRect.offset(-rootLoc[0], -rootLoc[1]);
            }
            double playWdp = playRect.width() / (double) density;
            double playHdp = playRect.height() / (double) density;

            int[] minTouchPx = {Integer.MAX_VALUE};
            collectMinInteractiveHeightPx(root, minTouchPx);
            double minTouchDp =
                    minTouchPx[0] == Integer.MAX_VALUE ? 0.0 : (minTouchPx[0] / (double) density);

            boolean titleOutsideSafe = false;
            if (spec != null
                    && spec.safeRectPx != null
                    && !spec.safeRectPx.isEmpty()
                    && !titleWinRect.isEmpty()) {
                int tol = Math.round(2f * density);
                if (titleWinRect.left < spec.safeRectPx.left - tol
                        || titleWinRect.top < spec.safeRectPx.top - tol
                        || titleWinRect.right > spec.safeRectPx.right + tol
                        || titleWinRect.bottom > spec.safeRectPx.bottom + tol) {
                    titleOutsideSafe = true;
                }
            }

            org.json.JSONObject json = new org.json.JSONObject();
            json.put("posture", spec != null ? spec.posture.name() : "UNKNOWN");
            json.put("homeMode", spec != null ? spec.homeMode.name() : "UNKNOWN");
            json.put("detailMode", spec != null ? spec.detailMode.name() : "UNKNOWN");
            json.put("windowWidthDp", spec != null ? spec.windowWidthDp : 0.0);
            json.put("windowHeightDp", spec != null ? spec.windowHeightDp : 0.0);
            json.put("density", density);
            json.put("fontScale", spec != null ? spec.fontScale : 1.0);
            json.put("safeRect", rectPxToJson(spec != null ? spec.safeRectPx : null));
            json.put("hingeRect", rectPxToJson(spec != null ? spec.hingeRectPx : null));
            json.put("primaryPane", rectPxToJson(spec != null ? spec.primaryPanePx : null));
            json.put("secondaryPane", rectPxToJson(spec != null ? spec.secondaryPanePx : null));
            json.put("titleShowingClearLogo", showingLogo);
            json.put("titleLogoBounds", rectToJson(logoWinRect));
            json.put("titleContentDescription", cd == null ? "" : cd.toString());
            json.put("titleTextVisible", titleTextVisible);
            json.put(
                    "backdropPortraitAmbientActive",
                    backdropView != null && backdropView.isPortraitAmbientExtensionActive());
            json.put(
                    "backdropTextRightClearancePx",
                    backdropView != null ? backdropView.getRecommendedTextRightClearancePx() : 0);
            json.put("primaryPlayRect", rectToJson(playRect));
            json.put("primaryPlayWidthDp", playWdp);
            json.put("primaryPlayHeightDp", playHdp);
            json.put("homeHeroIndex", MobileHomePage.getActiveHeroIndex());
            json.put("homeHeroVideoId", MobileHomePage.getActiveHeroVideoId());
            json.put("detailLineIndex", MobileDetailScreen.getActiveDetailLineIndex());
            json.put("detailEpisodeIndex", MobileDetailScreen.getActiveDetailEpisodeIndex());
            json.put("detailScrollY", MobileDetailScreen.getActiveDetailScrollY());
            json.put("detailHasInlinePlayer", inlinePlayer != null && !inlinePlayer.isClosed());
            json.put("inlinePlayerCreationCount", MobileInlinePlayer.getInstanceCreationCount());
            json.put("inlineEngineCreationCount", MobileInlinePlayer.getEngineCreationCount());
            json.put("clearLogoNetworkFetchCount", MobileClearLogoResolver.getNetworkFetchCount());
            json.put("clearLogoCacheHitCount", MobileClearLogoResolver.getCacheHitCount());
            json.put("minInteractiveTouchHeightDp", minTouchDp);
            json.put("anyTitleOutsideSafeRect", titleOutsideSafe);

            String serialized = json.toString();
            File outFile = new File(getCacheDir(), "qa_metrics.json");
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                fos.write(serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            android.util.Log.i("MarcoQA", "MARCO_QA_METRICS: " + serialized);
        } catch (Throwable e) {
            android.util.Log.w("MarcoQA", "dumpQaMetrics failed", e);
        }
    }
}
