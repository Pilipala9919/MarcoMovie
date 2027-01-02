package com.pilipala.marcomovie;

import android.app.Dialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewParent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immersive Mobile & Tablet Video Detail Screen (Day/Night {@link MobileTheme} + {@link
 * MobileIcons} + {@link MobileMotion}): - Full-bleed poster hero at physical screen top with a
 * persistent cinematic dark scrim so white hero typography, metadata pills, and floating vector
 * controls stay crisp over any artwork - Rounded Day/Night lower content surface ({@code bgCanvas}
 * / borderless {@code bgCard} & {@code bgSubtle}) with animated synopsis expand/collapse, heart
 * pop-bounce, progressive single-episode decluttering (hides sort/all-episodes on single-episode
 * movies), smart single-line source pill, and scroll-preserving line/episode switching.
 */
final class MobileDetailScreen {
    private MobileDetailScreen() {}

    /** The player's existing show/detach lifecycle also owns the compact detail layout. */
    private static final class InlineSlot extends FrameLayout {
        Runnable onDisplayChanged;

        InlineSlot(MainActivity activity) {
            super(activity);
        }

        @Override
        public void setVisibility(int visibility) {
            boolean changed = getVisibility() != visibility;
            super.setVisibility(visibility);
            if (changed && onDisplayChanged != null) onDisplayChanged.run();
        }
    }

    private static int activeTmdbId = 0;
    private static boolean activeTmdbIsTv = true;
    private static String activeTmdbVideoKey = "";
    private static String activeTmdbOriginalTitle = "";
    private static String activeTmdbOriginalLang = "";
    private static String activeTmdbOriginCountries = "";
    private static String activeTmdbBackdropUrl = "";
    private static String activeTmdbGenres = "";
    private static String activeTmdbYear = "";
    private static String activeTmdbOverview = "";
    private static String activeTmdbCast = "";
    private static String activeDoubanYear = "";
    private static String activeDoubanCountries = "";
    private static String activeDoubanGenres = "";
    private static String activeDoubanCategory = "";
    private static String activeDoubanId = "";
    private static String activeDoubanVideoKey = "";
    private static volatile String activeDetailSiteKey = "";

    static String activeDetailSiteKey() {
        return activeDetailSiteKey;
    }

    static String activeTmdbKeyForVideo(Cms.Site site, Cms.Video video) {
        if (site == null || video == null || activeTmdbId <= 0) return "";
        if (!tmdbVideoKey(site, video).equals(activeTmdbVideoKey)) return "";
        return WatchHistory.formatTmdbKey(activeTmdbId, activeTmdbIsTv);
    }

    static String activeDoubanIdForVideo(Cms.Site site, Cms.Video video) {
        if (video == null) return "";
        if (site != null
                && !activeDoubanId.isEmpty()
                && tmdbVideoKey(site, video).equals(activeDoubanVideoKey)) {
            return activeDoubanId;
        }
        return WatchHistory.sanitizeDoubanId(video.doubanId);
    }

    static String activeMediaYearForVideo(Cms.Site site, Cms.Video video) {
        if (video == null) return "";
        if (site != null) {
            String key = tmdbVideoKey(site, video);
            if (key.equals(activeTmdbVideoKey)) {
                String ty = WatchHistory.sanitizeMediaYear(activeTmdbYear);
                if (!ty.isEmpty()) return ty;
            }
            if (key.equals(activeDoubanVideoKey)) {
                String dy = WatchHistory.sanitizeMediaYear(activeDoubanYear);
                if (!dy.isEmpty()) return dy;
            }
        }
        return WatchHistory.sanitizeMediaYear(video.year);
    }

    private static void backfillCanonicalIdentity(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            String tmdbKey,
            String doubanId,
            String mediaYear) {
        if (a == null || a.privateMode || site == null || video == null) return;
        if (site.key == null
                || site.key.isEmpty()
                || MobileCuratedDiscovery.isCuratedSite(site)
                || video.id == null
                || video.id.isEmpty()) {
            return;
        }
        String ct = WatchHistory.sanitizeTmdbKey(tmdbKey);
        String cd = WatchHistory.sanitizeDoubanId(doubanId);
        String cy = WatchHistory.sanitizeMediaYear(mediaYear);
        if (ct.isEmpty() && cd.isEmpty() && cy.isEmpty()) return;
        String targetHistorySiteKey =
                (a.playingBookmark != null
                                && WatchHistory.matchesSite(a.playingBookmark, site)
                                && a.playingBookmark.site != null
                                && !a.playingBookmark.site.isEmpty())
                        ? a.playingBookmark.site
                        : site.key;
        WatchHistory.enqueueEnrichIdentity(
                a.historyPersistence(), targetHistorySiteKey, video.id, ct, cd, cy);
        if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
            a.inlinePlayer.updateCanonicalIdentity(ct, cd, cy);
        }
        if (a.playingBookmark != null
                && WatchHistory.matchesSite(a.playingBookmark, site)
                && Objects.equals(a.playingBookmark.id, video.id)) {
            if (!ct.isEmpty()) a.playingBookmark.tmdbKey = ct;
            if (!cd.isEmpty()) a.playingBookmark.doubanId = cd;
            if (!cy.isEmpty()
                    && WatchHistory.sanitizeMediaYear(a.playingBookmark.mediaYear).isEmpty()) {
                a.playingBookmark.mediaYear = cy;
            }
        }
    }

    private static MobileDetailRoutePicker.DetailRouteSession activeRouteSession;
    private static final Map<Integer, TmdbService.EpisodeStill> activeTmdbEpisodes =
            new HashMap<>();
    private static final Map<String, String> activeAiEpisodeTitles = new HashMap<>();
    private static volatile String selectedEpisodeLine = "";
    private static volatile String selectedEpisodeLineId = "";
    private static volatile int selectedEpisodeLineIndex = -1;
    private static volatile int selectedEpisodeIndex = -1;
    private static volatile boolean userSelectedDetailTarget = false;
    private static boolean awaitingExplicitReselection = false;
    private static int activeDetailLineIndex = -1;
    private static int activeDetailPage = 0;
    private static boolean activeVideoDescending = false;
    private static java.lang.ref.WeakReference<DetailPostureHost> sActiveHost =
            new java.lang.ref.WeakReference<>(null);

    private static final int DETAIL_KIND_SINGLE_PORTRAIT = 0;
    private static final int DETAIL_KIND_TWO_PANE = 1;
    private static final int DETAIL_KIND_TABLETOP = 2;
    private static final int DETAIL_KIND_TABLET_PORTRAIT = 3;
    private static final int DETAIL_KIND_TABLET_LANDSCAPE = 4;

    private static boolean isJvmStubError(Throwable t) {
        Throwable cur = t;
        for (int i = 0; cur != null && i < 5; i++) {
            if (cur instanceof LinkageError) return true;
            String msg = cur.getMessage();
            if (msg != null && msg.contains("Stub!")) return true;
            if (cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return false;
    }

    private static void markMobileDetailScreen(MainActivity a) {
        if (a == null || a.current == null) return;
        try {
            a.current.mobileDetail = true;
        } catch (NoSuchFieldError ignored) {
        }
    }

    private static MobileWindowTracker safeWindowTracker(MainActivity a) {
        if (a == null) return null;
        try {
            return a.windowTracker;
        } catch (LinkageError ignored) {
            return null;
        }
    }

    private static boolean isInlinePlayerClosed(MobileInlinePlayer p) {
        if (p == null) return true;
        try {
            return p.isClosed();
        } catch (LinkageError ignored) {
            return false;
        }
    }

    private static void rebindLiveInlinePlayer(
            MainActivity a, FrameLayout slot, int targetW, int targetH, int topInsetPx) {
        if (a == null || a.inlinePlayer == null || slot == null) return;
        try {
            a.inlinePlayer.rebindHostSlot(slot, targetW, targetH, topInsetPx);
        } catch (LinkageError ignored) {
        }
    }

    private static void applyInlineSheetPosture(
            InlineDetailSheet sheet, MobilePostureLayout.Spec spec) {
        if (sheet == null || spec == null) return;
        try {
            sheet.applyPostureSpec(spec);
        } catch (LinkageError ignored) {
        }
    }

    private static void syncInlineSheetTitle(InlineDetailSheet sheet, String title) {
        if (sheet == null) return;
        try {
            sheet.syncTitleText(title);
        } catch (LinkageError ignored) {
        }
    }

    private static void resolveHdPortraitPosterCompat(
            MainActivity a,
            String rawTitle,
            String rawYear,
            String rawActor,
            String rawDirector,
            String rawPosterUrl,
            boolean allowThirdPartyLookup,
            MainActivity.Done<Bitmap> onResolved) {
        try {
            ImmersivePoster.resolveHdPortraitPoster(
                    a,
                    rawTitle,
                    rawYear,
                    rawActor,
                    rawDirector,
                    rawPosterUrl,
                    allowThirdPartyLookup,
                    onResolved);
        } catch (NoSuchMethodError e) {
            if (allowThirdPartyLookup) {
                ImmersivePoster.resolveHdPortraitPoster(
                        a, rawTitle, rawYear, rawActor, rawDirector, rawPosterUrl, onResolved);
            }
        }
    }

    private static MobileImmersiveBackdropView tryCreateImmersiveBackdrop(MainActivity a) {
        try {
            MobileImmersiveBackdropView view = new MobileImmersiveBackdropView(a);
            view.configureAppearance(
                    MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT,
                    MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER,
                    true,
                    0xFF0A0B0E,
                    true);
            return view;
        } catch (Throwable t) {
            if (isJvmStubError(t)) return null;
            throw t;
        }
    }

    private static MobileArtisticTitleView tryCreateArtisticTitleView(MainActivity a) {
        try {
            MobileArtisticTitleView view = new MobileArtisticTitleView(a);
            view.configureLayout(200, 80, true, true, true, 1.0f, true);
            return view;
        } catch (Throwable t) {
            if (isJvmStubError(t)) return null;
            throw t;
        }
    }

    private static void disableClippingCompat(ViewGroup vg) {
        if (vg == null) return;
        try {
            vg.setClipChildren(false);
            vg.setClipToPadding(false);
        } catch (LinkageError ignored) {
        }
    }

    private static void applyHorizontalStripBleed(View candidate, int bleedL, int bleedR) {
        if (!(candidate instanceof HorizontalScrollView)) return;
        HorizontalScrollView hsv = (HorizontalScrollView) candidate;
        int safeL = Math.max(0, bleedL);
        int safeR = Math.max(0, bleedR);
        disableClippingCompat(hsv);
        hsv.setPadding(safeL, hsv.getPaddingTop(), safeR, hsv.getPaddingBottom());
        ViewGroup.LayoutParams rawLp = hsv.getLayoutParams();
        if (rawLp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) rawLp;
            if (mlp.leftMargin != -safeL || mlp.rightMargin != -safeR) {
                mlp.leftMargin = -safeL;
                mlp.rightMargin = -safeR;
                hsv.setLayoutParams(mlp);
            }
        }
    }

    static int computeEpisodePillBouncePadPx(int pillHeightPx, float density) {
        float safeDensity = density > 0f ? density : 1f;
        int minPad = Math.round(8f * safeDensity);
        // MobileMotion.popBounce peaks up to 1.24x (+12% per side); reserve >= 14% headroom.
        int scalePad = Math.round(Math.max(0, pillHeightPx) * 0.14f);
        return Math.max(minPad, scalePad);
    }

    private static int computeEpisodePillBouncePadPx(MainActivity a) {
        int pillPx = resolveLiveMinTouchPx(a);
        float density =
                a != null && a.getResources() != null
                        ? a.getResources().getDisplayMetrics().density
                        : 1f;
        return computeEpisodePillBouncePadPx(pillPx, density);
    }

    static final long DETAIL_INLINE_MORPH_DURATION_MS = 540L;
    private static final int DETAIL_INK_PRIMARY = 0xF5FFFFFF;
    private static final int DETAIL_INK_SECONDARY = 0xCCFFFFFF;
    private static final int DETAIL_INK_TERTIARY = 0x99FFFFFF;
    private static final int DETAIL_INK_ACCENT = 0xFF7DD3FC;

    private static GradientDrawable detailPosterCardBg(MainActivity a, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(0x20FFFFFF);
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(MobileTheme.hairlinePx(a), 0x33FFFFFF);
        return d;
    }

    private static GradientDrawable detailPosterChipBg(
            MainActivity a, boolean active, float radiusDp) {
        MobileTheme.Palette p = MobileTheme.of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(active ? MobileTheme.withAlpha(p.accent, 0x44) : 0x1EFFFFFF);
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(
                MobileTheme.hairlinePx(a),
                active ? MobileTheme.withAlpha(p.accent, 0x99) : 0x33FFFFFF);
        return d;
    }

    private static android.view.animation.Interpolator createDetailMorphInterpolator() {
        return new android.view.animation.PathInterpolator(0.20f, 1.0f, 0.32f, 1.0f);
    }

    private static boolean isHttpUrl(String url) {
        if (url == null) return false;
        String t = url.trim().toLowerCase(Locale.ROOT);
        return t.startsWith("http://") || t.startsWith("https://");
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static final java.util.regex.Pattern EPISODIC_NAME_RE =
            java.util.regex.Pattern.compile(
                    "(?i)(?:第\\s*[0-9一二三四五六七八九十百零〇]+\\s*[集话期回]|\\b(?:EP?|S\\d{1,2}E)\\s*0*\\d+\\b)");

    private static boolean looksLikeEpisodicLine(Cms.Line line) {
        if (line == null || line.episodes == null || line.episodes.size() <= 1) return false;
        if (line.episodes.size() >= 3) return true;
        for (Cms.Episode ep : line.episodes) {
            if (ep != null && ep.name != null && EPISODIC_NAME_RE.matcher(ep.name).find()) {
                return true;
            }
        }
        return false;
    }

    private static String resolveDetailMediaType(Cms.Video v) {
        if (activeTmdbId > 0) {
            return activeTmdbIsTv ? "tv" : "movie";
        }
        if (!activeDoubanCategory.isEmpty()) {
            String dbCat = activeDoubanCategory.trim();
            if ("电影".equals(dbCat)) return "movie";
            if ("电视剧".equals(dbCat)
                    || "剧集".equals(dbCat)
                    || "动漫".equals(dbCat)
                    || "综艺".equals(dbCat)) {
                return "tv";
            }
        }
        if (v != null) {
            String curatedCat = MobileCuratedDiscovery.explicitCuratedCategoryFor(v);
            if (MobileCuratedDiscovery.CAT_ANIME.equals(curatedCat)
                    || MobileCuratedDiscovery.CAT_DRAMA.equals(curatedCat)
                    || MobileCuratedDiscovery.CAT_VARIETY.equals(curatedCat)) {
                return "tv";
            }
            if (MobileCuratedDiscovery.CAT_MOVIE.equals(curatedCat)) {
                return "movie";
            }
            String tag = safeTrim(v.tag).toLowerCase(Locale.ROOT);
            if ("movie".equals(tag) || "tv".equals(tag)) return tag;
            String tagKind = TmdbService.classifyCmsTagKind(v.tag);
            if (!tagKind.isEmpty()) return tagKind;
            if (v.lines != null) {
                for (Cms.Line line : v.lines) {
                    if (looksLikeEpisodicLine(line)) {
                        return "tv";
                    }
                }
            }
            String rem = safeTrim(v.remarks);
            if (rem.contains("集") || rem.contains("期") || rem.contains("更至")) {
                return "tv";
            }
        }
        return "";
    }

    private static String preferredLanguageForDetail(MainActivity a) {
        if (a != null) {
            String pref = safeTrim(a.mobilePrefs().getString(Prefs.TMDB_LANGUAGE, "zh-CN"));
            if (!pref.isEmpty()) return pref;
        }
        return "zh-CN";
    }

    private static void detachFromParent(View v) {
        if (v == null) return;
        ViewParent parent = v.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(v);
        }
    }

    static void attachLoadingStateInDetailsBody(
            TextView loadingState, LinearLayout detailsBody, boolean[] loadingDetached) {
        if (loadingState == null || detailsBody == null) return;
        if (loadingDetached != null && loadingDetached.length > 0) {
            loadingDetached[0] = false;
        }
        detachFromParent(loadingState);
        detailsBody.removeAllViews();
        loadingState.setVisibility(View.VISIBLE);
        detailsBody.addView(loadingState, new LinearLayout.LayoutParams(-1, -2));
    }

    static void ensureLoadingStateVisible(
            TextView loadingState, LinearLayout detailsBody, boolean[] loadingDetached) {
        if (loadingState == null) return;
        if (loadingDetached != null && loadingDetached.length > 0) {
            loadingDetached[0] = false;
        }
        if (loadingState.getParent() == null && detailsBody != null) {
            detailsBody.removeAllViews();
            detailsBody.addView(loadingState, new LinearLayout.LayoutParams(-1, -2));
        }
        loadingState.setVisibility(View.VISIBLE);
    }

    static MobilePostureLayout.Spec computeDetailPostureSpec(MainActivity a) {
        MobileWindowTracker tracker = safeWindowTracker(a);
        if (tracker != null) {
            return tracker.computeSpec(0, 0, 0, 0);
        }
        float density = 1f;
        float fontScale = 1f;
        int w = 1080;
        int h = 2400;
        int topInset = 0;
        int botInset = 0;
        boolean reduced = false;
        if (a != null) {
            try {
                if (a.getResources() != null && a.getResources().getDisplayMetrics() != null) {
                    density = Math.max(1f, a.getResources().getDisplayMetrics().density);
                }
                if (a.getResources() != null && a.getResources().getConfiguration() != null) {
                    fontScale = Math.max(0.75f, a.getResources().getConfiguration().fontScale);
                }
            } catch (Throwable ignored) {
            }
            w = Math.max(1, a.windowWidth());
            h = Math.max(1, a.windowHeight());
            topInset = Math.max(0, getStatusBarHeight(a));
            botInset = Math.max(0, a.navigationBarHeight());
            reduced = MobileMotion.isReduced(a);
        }
        MobileWindowState.WindowSnapshot snap =
                new MobileWindowState.WindowSnapshot(
                        w,
                        h,
                        density,
                        fontScale,
                        new MobileWindowState.InsetsPx(0, topInset, 0, botInset),
                        MobileWindowState.InsetsPx.EMPTY,
                        null,
                        MobileWindowState.FoldFeatureInfo.NONE,
                        false,
                        reduced);
        return MobilePostureLayout.compute(snap, 0, 0, 0, 0);
    }

    static int resolveLiveMinTouchPx(MainActivity a) {
        MobilePostureLayout.Spec spec = computeDetailPostureSpec(a);
        if (spec != null && spec.minTouchTargetPx > 0) {
            return spec.minTouchTargetPx;
        }
        return a != null ? a.dp(48) : 48;
    }

    static int getActiveDetailLineIndex() {
        return activeDetailLineIndex;
    }

    static int getActiveDetailEpisodeIndex() {
        return selectedEpisodeIndex;
    }

    static MobilePostureLayout.Spec getActiveDetailSpec() {
        DetailPostureHost host = sActiveHost.get();
        return host != null ? host.activeSpec : null;
    }

    static MobileArtisticTitleView getActiveTitleView() {
        DetailPostureHost host = sActiveHost.get();
        return host != null ? host.artisticTitleView : null;
    }

    static MobileImmersiveBackdropView getActiveBackdropView() {
        DetailPostureHost host = sActiveHost.get();
        return host != null ? host.immersiveBackdrop : null;
    }

    static View getActivePrimaryPlayView() {
        DetailPostureHost host = sActiveHost.get();
        if (host == null || host.root == null) return null;
        return host.root.findViewWithTag("detail-play");
    }

    static int getActiveDetailScrollY() {
        DetailPostureHost host = sActiveHost.get();
        if (host == null) return 0;
        if (host.inlineSheetRef != null
                && host.inlineSheetRef[0] != null
                && host.inlineSheetRef[0].contentScroll != null
                && host.inlineSlot != null
                && host.inlineSlot.getVisibility() == View.VISIBLE
                && host.currentLayoutKind != DETAIL_KIND_TWO_PANE
                && host.currentLayoutKind != DETAIL_KIND_TABLETOP) {
            return host.inlineSheetRef[0].contentScroll.getScrollY();
        }
        if (host.currentLayoutKind == DETAIL_KIND_TWO_PANE
                || host.currentLayoutKind == DETAIL_KIND_TABLETOP) {
            return host.secondaryScrollView != null ? host.secondaryScrollView.getScrollY() : 0;
        }
        return host.scrollView != null ? host.scrollView.getScrollY() : 0;
    }

    /**
     * Container-only posture relayout for fold/unfold/rotate/split-screen changes. Preserves loaded
     * video, TMDB metadata, line/episode selection, scroll offset, and any live {@link
     * MobileInlinePlayer} instance without rebuilding the detail screen or engine.
     */
    static void relayoutForCurrentPosture(MainActivity a) {
        if (a == null || a.isFinishing()) return;
        DetailPostureHost host = sActiveHost.get();
        if (host == null || host.a != a || host.generation != a.generation || host.root != a.root) {
            return;
        }
        if (host.inSystemPip) return;
        MobilePostureLayout.Spec spec = computeDetailPostureSpec(a);
        host.applyPostureLayout(spec);
    }

    static boolean isShowingVideo(MainActivity a, Cms.Site s, Cms.Video v) {
        if (a == null || s == null || v == null) return false;
        DetailPostureHost host = sActiveHost.get();
        if (host == null || host.a != a || host.generation != a.generation || host.root != a.root) {
            return false;
        }
        Cms.Site curS =
                host.activeSiteRef != null && host.activeSiteRef.length > 0
                        ? host.activeSiteRef[0]
                        : null;
        Cms.Video curV =
                host.activeVideoRef != null && host.activeVideoRef.length > 0
                        ? host.activeVideoRef[0]
                        : null;
        if (curS == null || curV == null) return false;
        if (!Objects.equals(curS.key, s.key)) return false;
        String curId = curV.id == null ? "" : curV.id.trim();
        String wantId = v.id == null ? "" : v.id.trim();
        if (!curId.isEmpty() && !wantId.isEmpty()) {
            return curId.equals(wantId);
        }
        String curTitle = curV.title == null ? "" : curV.title.trim();
        String wantTitle = v.title == null ? "" : v.title.trim();
        return !curTitle.isEmpty() && curTitle.equals(wantTitle);
    }

    static void setSystemPipMode(MainActivity a, boolean inPip) {
        if (a == null) return;
        DetailPostureHost host = sActiveHost.get();
        if (host == null || host.a != a || host.generation != a.generation || host.root != a.root) {
            return;
        }
        host.setSystemPipMode(inPip);
    }

    private static final class DetailPostureHost {
        final MainActivity a;
        int generation;
        final FrameLayout root;
        final LinearLayout outerStack;
        final InlineSlot inlineSlot;
        final FrameLayout stageFrame;
        final PortraitBackdropView portraitBackdrop;
        final MobileImmersiveBackdropView immersiveBackdrop;
        final PosterHookImageView posterHook;
        final ScrollView scrollView;
        final ScrollView secondaryScrollView;
        final LinearLayout mainCol;
        final FrameLayout heroStage;
        final LinearLayout heroCopyCol;
        final MobileArtisticTitleView artisticTitleView;
        final TextView titleView;
        final LinearLayout pillsRow;
        final LinearLayout lowerBody;
        final HorizontalScrollView ratingScroll;
        final LinearLayout playBtnWrap;
        final LinearLayout synopsisWrap;
        final TextView loadingState;
        final LinearLayout detailsBody;
        final TextView posterTitle;
        final LinearLayout topNavRow;
        final FrameLayout backBtn;
        final LinearLayout sourceTopPill;
        final LinearLayout rightActionPill;
        final FrameLayout downloadTopBtn;
        final FrameLayout favTopBtn;
        final InlineDetailSheet[] inlineSheetRef;
        final int[] beforeInlineScroll;
        final Cms.Video[] activeVideoRef;
        final Cms.Site[] activeSiteRef;
        final Runnable rebindArtworkAndLogo;
        final boolean[] loadingDetached;
        MobilePostureLayout.Spec activeSpec;
        MobileDetailRoutePicker.SourceApplier routeApplier;
        MobileDetailRoutePicker.StatusObserver routeObserver;
        int currentLayoutKind = -1;
        int lastTitleMaxWidthPx = 0;
        int lastHeroStageWidthPx = 0;
        int lastHeroStageHeightPx = 0;
        int lastHeroCopyBaseLeftPad = 0;
        int lastHeroCopyBaseRightPad = 0;
        int episodeBleedLeftPx = 0;
        int episodeBleedRightPx = 0;
        int castBleedLeftPx = 0;
        int castBleedRightPx = 0;
        boolean lastHeroCentered = true;
        boolean lastHeroDarkBackdrop = true;
        boolean lastPortraitAmbientActive = false;

        DetailPostureHost(
                MainActivity a,
                int generation,
                FrameLayout root,
                LinearLayout outerStack,
                InlineSlot inlineSlot,
                FrameLayout stageFrame,
                PortraitBackdropView portraitBackdrop,
                MobileImmersiveBackdropView immersiveBackdrop,
                PosterHookImageView posterHook,
                ScrollView scrollView,
                ScrollView secondaryScrollView,
                LinearLayout mainCol,
                FrameLayout heroStage,
                LinearLayout heroCopyCol,
                MobileArtisticTitleView artisticTitleView,
                TextView titleView,
                LinearLayout pillsRow,
                LinearLayout lowerBody,
                HorizontalScrollView ratingScroll,
                LinearLayout playBtnWrap,
                LinearLayout synopsisWrap,
                TextView loadingState,
                LinearLayout detailsBody,
                TextView posterTitle,
                LinearLayout topNavRow,
                FrameLayout backBtn,
                LinearLayout sourceTopPill,
                LinearLayout rightActionPill,
                FrameLayout downloadTopBtn,
                FrameLayout favTopBtn,
                InlineDetailSheet[] inlineSheetRef,
                int[] beforeInlineScroll,
                Cms.Video[] activeVideoRef,
                Cms.Site[] activeSiteRef,
                Runnable rebindArtworkAndLogo,
                boolean[] loadingDetached) {
            this.a = a;
            this.generation = generation;
            this.root = root;
            this.outerStack = outerStack;
            this.inlineSlot = inlineSlot;
            this.stageFrame = stageFrame;
            this.portraitBackdrop = portraitBackdrop;
            this.immersiveBackdrop = immersiveBackdrop;
            this.posterHook = posterHook;
            this.scrollView = scrollView;
            this.secondaryScrollView = secondaryScrollView;
            this.mainCol = mainCol;
            this.heroStage = heroStage;
            this.heroCopyCol = heroCopyCol;
            this.artisticTitleView = artisticTitleView;
            this.titleView = titleView;
            this.pillsRow = pillsRow;
            this.lowerBody = lowerBody;
            this.ratingScroll = ratingScroll;
            this.playBtnWrap = playBtnWrap;
            this.synopsisWrap = synopsisWrap;
            this.loadingState = loadingState;
            this.detailsBody = detailsBody;
            this.posterTitle = posterTitle;
            this.topNavRow = topNavRow;
            this.backBtn = backBtn;
            this.sourceTopPill = sourceTopPill;
            this.rightActionPill = rightActionPill;
            this.downloadTopBtn = downloadTopBtn;
            this.favTopBtn = favTopBtn;
            this.inlineSheetRef = inlineSheetRef;
            this.beforeInlineScroll = beforeInlineScroll;
            this.activeVideoRef = activeVideoRef;
            this.activeSiteRef = activeSiteRef;
            this.rebindArtworkAndLogo = rebindArtworkAndLogo;
            this.loadingDetached = loadingDetached;
        }

        static boolean isTabletLandscapeTwoPane(MobilePostureLayout.Spec spec) {
            return spec != null
                    && spec.posture == MobilePostureLayout.Posture.TABLET_LANDSCAPE
                    && spec.detailIsTwoPane;
        }

        private int classifyKind(MobilePostureLayout.Spec spec) {
            if (spec == null) return DETAIL_KIND_SINGLE_PORTRAIT;
            if (spec.detailIsTabletop) return DETAIL_KIND_TABLETOP;
            if (spec.detailIsTwoPane) return DETAIL_KIND_TWO_PANE;
            if (spec.detailMode == MobilePostureLayout.HeroLayoutMode.TABLET_LANDSCAPE_STAGE_16_9) {
                return DETAIL_KIND_TABLET_LANDSCAPE;
            }
            if (spec.detailMode == MobilePostureLayout.HeroLayoutMode.TABLET_PORTRAIT_LEFT_REVEAL) {
                return DETAIL_KIND_TABLET_PORTRAIT;
            }
            return DETAIL_KIND_SINGLE_PORTRAIT;
        }

        void syncHorizontalStripsBleed() {
            if (detailsBody != null) {
                applyHorizontalStripBleed(
                        detailsBody.findViewWithTag("detail-media-badges"),
                        episodeBleedLeftPx,
                        episodeBleedRightPx);
                applyHorizontalStripBleed(
                        detailsBody.findViewWithTag("detail-episodes-compact-grid"),
                        episodeBleedLeftPx,
                        episodeBleedRightPx);
                applyHorizontalStripBleed(
                        detailsBody.findViewWithTag("detail-episodes-detail-list"),
                        episodeBleedLeftPx,
                        episodeBleedRightPx);
                applyHorizontalStripBleed(
                        detailsBody.findViewWithTag("detail-episodes-still-scroll"),
                        episodeBleedLeftPx,
                        episodeBleedRightPx);
                applyHorizontalStripBleed(
                        detailsBody.findViewWithTag("detail-episodes-group-scroll"),
                        episodeBleedLeftPx,
                        episodeBleedRightPx);
            }
            if (synopsisWrap != null) {
                applyHorizontalStripBleed(
                        synopsisWrap.findViewWithTag("detail-cast-avatars-row"),
                        castBleedLeftPx,
                        castBleedRightPx);
            }
        }

        void syncCinemaBackdropSurfaces() {
            if (inSystemPip || portraitBackdrop == null) return;
            DetailDiffusionPalette diff = portraitBackdrop.currentDiffusionPalette();
            boolean playingInline =
                    inlineSlot.getVisibility() == View.VISIBLE
                            || (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer));
            if (inlineSheetRef != null && inlineSheetRef[0] != null) {
                inlineSheetRef[0].setSurfaceColor(diff.softMistColor);
            }
            if (immersiveBackdrop != null) {
                immersiveBackdrop.setCanvasColor(diff.seamColor);
            }
            if (currentLayoutKind == DETAIL_KIND_TWO_PANE
                    || currentLayoutKind == DETAIL_KIND_TABLETOP) {
                root.setBackground(
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {
                                    diff.seamColor, diff.midDiffusionColor, diff.softMistColor
                                }));
                lowerBody.setBackgroundColor(Color.TRANSPARENT);
            } else if (currentLayoutKind == DETAIL_KIND_TABLET_PORTRAIT
                    || currentLayoutKind == DETAIL_KIND_TABLET_LANDSCAPE) {
                root.setBackgroundColor(diff.softMistColor);
                stageFrame.setBackgroundColor(diff.softMistColor);
                if (playingInline) {
                    lowerBody.setBackgroundColor(diff.softMistColor);
                } else {
                    lowerBody.setBackground(
                            new GradientDrawable(
                                    GradientDrawable.Orientation.TOP_BOTTOM,
                                    new int[] {
                                        diff.seamColor, diff.midDiffusionColor, diff.softMistColor
                                    }));
                }
            } else {
                root.setBackgroundColor(diff.softMistColor);
                stageFrame.setBackgroundColor(diff.softMistColor);
                lowerBody.setBackgroundColor(
                        playingInline ? diff.softMistColor : Color.TRANSPARENT);
            }
        }

        void syncAmbientRightClearance() {
            if (immersiveBackdrop == null || artisticTitleView == null || activeSpec == null) {
                return;
            }
            if (currentLayoutKind != DETAIL_KIND_TABLET_LANDSCAPE
                    && currentLayoutKind != DETAIL_KIND_TABLET_PORTRAIT) {
                return;
            }
            boolean active = immersiveBackdrop.isPortraitAmbientExtensionActive();
            int clearance = active ? immersiveBackdrop.getRecommendedTextRightClearancePx() : 0;
            int nextRightPad = Math.max(lastHeroCopyBaseRightPad, clearance);
            if (heroCopyCol.getPaddingRight() != nextRightPad) {
                heroCopyCol.setPadding(
                        heroCopyCol.getPaddingLeft(),
                        heroCopyCol.getPaddingTop(),
                        nextRightPad,
                        heroCopyCol.getPaddingBottom());
            }
            int availW =
                    Math.max(
                            a.dp(140),
                            lastHeroStageWidthPx - lastHeroCopyBaseLeftPad - nextRightPad);
            int targetMaxW = Math.min(activeSpec.detailHeroTitleMaxWidthPx, availW);
            if (targetMaxW != lastTitleMaxWidthPx || active != lastPortraitAmbientActive) {
                lastTitleMaxWidthPx = targetMaxW;
                lastPortraitAmbientActive = active;
                MobileTheme.Palette p = MobileTheme.of(a);
                boolean reduced =
                        MobileMotion.isReduced(a)
                                || (safeWindowTracker(a) != null
                                        && safeWindowTracker(a).currentSnapshot().reducedMotion);
                artisticTitleView.configureLayout(
                        targetMaxW,
                        activeSpec.detailHeroTitleMaxHeightPx,
                        lastHeroCentered,
                        lastHeroDarkBackdrop,
                        p.isDark,
                        activeSpec.fontScale,
                        reduced);
            }
        }

        private boolean relayoutInProgress;
        private boolean lastPlayingInline;
        private boolean inSystemPip;
        private android.view.ViewTreeObserver.OnPreDrawListener pendingInlineSlotPreDraw;
        private android.view.ViewTreeObserver.OnPreDrawListener pendingTitlePreDraw;
        private View pendingTitlePreDrawView;
        private final List<View> pipHiddenViews = new ArrayList<>();
        private final List<Integer> pipHiddenVisibilities = new ArrayList<>();
        private final List<View> pipExpandedAncestors = new ArrayList<>();
        private final List<ViewGroup.LayoutParams> pipSavedAncestorLps = new ArrayList<>();
        private android.graphics.drawable.Drawable pipSavedRootBg;
        private int pipSavedScrollY;
        private ScrollView activeScrollView;

        void setSystemPipMode(boolean inPip) {
            if (this.inSystemPip == inPip) return;
            this.inSystemPip = inPip;
            if (inPip) {
                pipHiddenViews.clear();
                pipHiddenVisibilities.clear();
                pipExpandedAncestors.clear();
                pipSavedAncestorLps.clear();
                pipSavedScrollY = scrollView != null ? scrollView.getScrollY() : 0;
                if (scrollView != null && pipSavedScrollY != 0) {
                    scrollView.scrollTo(0, 0);
                }
                pipSavedRootBg = root.getBackground();
                root.setBackgroundColor(Color.BLACK);
                View cur = inlineSlot;
                while (cur != null && cur != root) {
                    ViewParent vp = cur.getParent();
                    if (!(vp instanceof ViewGroup)) break;
                    ViewGroup parent = (ViewGroup) vp;
                    for (int i = 0; i < parent.getChildCount(); i++) {
                        View sibling = parent.getChildAt(i);
                        if (sibling != cur && sibling.getVisibility() != View.GONE) {
                            pipHiddenViews.add(sibling);
                            pipHiddenVisibilities.add(sibling.getVisibility());
                            sibling.setVisibility(View.GONE);
                        }
                    }
                    ViewGroup.LayoutParams oldLp = cur.getLayoutParams();
                    pipExpandedAncestors.add(cur);
                    pipSavedAncestorLps.add(oldLp);
                    ViewGroup.LayoutParams fullLp;
                    if (parent instanceof LinearLayout) {
                        fullLp = new LinearLayout.LayoutParams(-1, -1);
                    } else if (parent instanceof FrameLayout) {
                        fullLp = new FrameLayout.LayoutParams(-1, -1);
                    } else {
                        fullLp = new ViewGroup.LayoutParams(-1, -1);
                    }
                    cur.setLayoutParams(fullLp);
                    if (parent == root) break;
                    cur = parent;
                }
            } else {
                root.setBackground(pipSavedRootBg);
                pipSavedRootBg = null;
                for (int i = pipExpandedAncestors.size() - 1; i >= 0; i--) {
                    View v = pipExpandedAncestors.get(i);
                    ViewGroup.LayoutParams lp = pipSavedAncestorLps.get(i);
                    if (v != null && lp != null) {
                        v.setLayoutParams(lp);
                    }
                }
                for (int i = 0; i < pipHiddenViews.size(); i++) {
                    View v = pipHiddenViews.get(i);
                    int vis = pipHiddenVisibilities.get(i);
                    if (v != null) v.setVisibility(vis);
                }
                pipHiddenViews.clear();
                pipHiddenVisibilities.clear();
                pipExpandedAncestors.clear();
                pipSavedAncestorLps.clear();
                final int restoreY = pipSavedScrollY;
                pipSavedScrollY = 0;
                if (scrollView != null && restoreY > 0) {
                    scrollView.post(() -> scrollView.scrollTo(0, restoreY));
                }
            }
        }

        void syncInlineDisplayState() {
            if (relayoutInProgress || inSystemPip) return;
            if (activeSpec == null) {
                activeSpec = computeDetailPostureSpec(a);
            }
            applyPostureLayout(activeSpec);
        }

        void applyPostureLayout(MobilePostureLayout.Spec spec) {
            if (relayoutInProgress || inSystemPip) return;
            relayoutInProgress = true;
            try {
                applyPostureLayoutInner(spec);
            } finally {
                relayoutInProgress = false;
            }
        }

        private void applyPostureLayoutInner(MobilePostureLayout.Spec spec) {
            if (spec == null) spec = computeDetailPostureSpec(a);
            final MobileTheme.Palette p = MobileTheme.of(a);
            final int kind = classifyKind(spec);
            final boolean playingInline =
                    inlineSlot.getVisibility() == View.VISIBLE
                            || (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer));
            final boolean enteringInline = !lastPlayingInline && playingInline;
            final boolean exitingInline = lastPlayingInline && !playingInline;
            lastPlayingInline = playingInline;
            final boolean reduced =
                    MobileMotion.isReduced(a)
                            || (safeWindowTracker(a) != null
                                    && safeWindowTracker(a).currentSnapshot().reducedMotion);

            // Capture pre-transition window geometry of Play CTA & Hero Artistic Title BEFORE
            // reparenting so Detail -> Inline Player morphs the lower deck directly out of the Play
            // button and glides/shrinks the Artistic Title smoothly into the mini companion header!
            final int[] prePlayWinLoc = new int[2];
            boolean hasPrePlayRect = false;
            final int[] preTitleWinLoc = new int[2];
            int preTitleW = 0;
            int preTitleH = 0;
            boolean hasPreTitleRect = false;
            if (enteringInline && !reduced) {
                if (playBtnWrap != null
                        && UiCompat.isAttached(playBtnWrap)
                        && playBtnWrap.getWidth() > 0
                        && playBtnWrap.getHeight() > 0) {
                    playBtnWrap.getLocationInWindow(prePlayWinLoc);
                    hasPrePlayRect = true;
                }
                View titleSourceView =
                        (artisticTitleView != null
                                        && artisticTitleView.getVisibility() == View.VISIBLE)
                                ? artisticTitleView
                                : titleView;
                if (titleSourceView != null
                        && UiCompat.isAttached(titleSourceView)
                        && titleSourceView.getWidth() > 0
                        && titleSourceView.getHeight() > 0) {
                    titleSourceView.getLocationInWindow(preTitleWinLoc);
                    preTitleW = titleSourceView.getWidth();
                    preTitleH = titleSourceView.getHeight();
                    hasPreTitleRect = true;
                }
            }
            final boolean capturedPlayOrigin = hasPrePlayRect;
            final int capturedPlayTopY = prePlayWinLoc[1];
            final boolean capturedTitleOrigin = hasPreTitleRect;
            final float capturedTitleCenterX = preTitleWinLoc[0] + preTitleW * 0.5f;
            final float capturedTitleCenterY = preTitleWinLoc[1] + preTitleH * 0.5f;
            final int capturedTitleW = preTitleW;
            final int capturedTitleH = preTitleH;

            final int savedPrimaryY = scrollView.getScrollY();
            final int savedScrollY;
            if (activeScrollView != null) {
                savedScrollY = activeScrollView.getScrollY();
            } else if (a.scroll instanceof ScrollView) {
                savedScrollY = ((ScrollView) a.scroll).getScrollY();
            } else {
                savedScrollY = savedPrimaryY;
            }

            activeSpec = spec;
            int prevLayoutKind = currentLayoutKind;
            currentLayoutKind = kind;

            // Enforce >= 48dp touch targets on top navigation chrome and primary play CTA
            int minTouch =
                    (spec != null && spec.minTouchTargetPx > 0) ? spec.minTouchTargetPx : a.dp(48);
            updateTopChromeTouchTargets(minTouch);

            // Fast-path when single-column inline playback is ALREADY mounted (with
            // InlineDetailSheet
            // open) and stays in the same layout kind across orientation settle or inset updates:
            // update inline bounds and sheet posture IN PLACE without detaching
            // outerStack/inlineSlot
            // (avoiding SurfaceView destruction & stall!).
            if (playingInline
                    && kind == prevLayoutKind
                    && kind != DETAIL_KIND_TWO_PANE
                    && kind != DETAIL_KIND_TABLETOP
                    && outerStack.getParent() == root
                    && inlineSlot.getParent() == outerStack
                    && inlineSheetRef[0] != null
                    && inlineSheetRef[0].getParent() == stageFrame
                    && scrollView.getVisibility() == View.GONE) {
                int safeL = Math.max(0, spec.combinedSafeInsetsPx.left);
                int safeT = Math.max(getStatusBarHeight(a), spec.combinedSafeInsetsPx.top);
                int safeR = Math.max(0, spec.combinedSafeInsetsPx.right);
                int safeB = Math.max(0, spec.combinedSafeInsetsPx.bottom);
                int hPad = Math.max(a.dp(16), spec.horizontalMarginPx);
                int padL = Math.max(hPad, safeL + a.dp(12));
                int padR = Math.max(hPad, safeR + a.dp(12));
                int targetInlineW = spec.windowWidthPx;
                int targetInlineH =
                        Math.max(
                                a.dp(180),
                                Math.min(
                                        Math.round(spec.windowHeightPx * 0.48f),
                                        Math.round(targetInlineW * 9f / 16f) + safeT));
                rebindLiveInlinePlayer(a, inlineSlot, targetInlineW, targetInlineH, safeT);
                lowerBody.setPadding(padL, 0, padR, safeB + a.dp(40));
                episodeBleedLeftPx = padL;
                episodeBleedRightPx = padR;
                castBleedLeftPx = padL;
                castBleedRightPx = padR;
                syncHorizontalStripsBleed();
                if (inlineSheetRef[0] != null) {
                    applyInlineSheetPosture(inlineSheetRef[0], spec);
                }
                topNavRow.setVisibility(View.GONE);
                return;
            }

            // Fast-path when two-pane inline playback (Tablet Landscape / Book / Unfolded) is
            // already mounted and stays in two-pane mode across inset/focus settles: update inline
            // dimensions IN PLACE without detaching inlineSlot or tearing down the columns.
            if (playingInline
                    && kind == DETAIL_KIND_TWO_PANE
                    && prevLayoutKind == DETAIL_KIND_TWO_PANE
                    && inlineSlot.getParent() == mainCol
                    && scrollView.getVisibility() == View.VISIBLE) {
                int safeL = Math.max(0, spec.combinedSafeInsetsPx.left);
                int safeT = Math.max(getStatusBarHeight(a), spec.combinedSafeInsetsPx.top);
                int gapW =
                        (spec.hingeRectPx != null && spec.hingeRectPx.width() > 0)
                                ? Math.max(a.dp(16), spec.hingeRectPx.width())
                                : (isTabletLandscapeTwoPane(spec) ? a.dp(20) : a.dp(16));
                int leftW;
                if (spec.hingeRectPx != null && spec.hingeRectPx.width() > 0) {
                    leftW = Math.max(a.dp(160), spec.hingeRectPx.left);
                } else {
                    int primaryW =
                            spec.primaryPanePx != null && spec.primaryPanePx.width() > 0
                                    ? spec.primaryPanePx.width() + safeL
                                    : Math.round((spec.windowWidthPx - gapW) * 0.45f);
                    leftW =
                            Math.max(
                                    a.dp(180),
                                    Math.min(spec.windowWidthPx - a.dp(180) - gapW, primaryW));
                }
                int inlineLeftH =
                        Math.max(
                                a.dp(150),
                                Math.min(
                                        Math.round(spec.windowHeightPx * 0.52f),
                                        Math.round(leftW * 9f / 16f) + safeT));
                ViewGroup.LayoutParams ilp = inlineSlot.getLayoutParams();
                if (ilp != null && ilp.height != inlineLeftH) {
                    ilp.height = inlineLeftH;
                    inlineSlot.setLayoutParams(ilp);
                }
                rebindLiveInlinePlayer(a, inlineSlot, leftW, inlineLeftH, safeT);
                topNavRow.setVisibility(View.GONE);
                return;
            }

            // Preserve live MpvPlayer TextureView SurfaceTexture across posture reparenting
            // (e.g. phone landscape->portrait settle after returning from fullscreen) so
            // detachFromParent(inlineSlot) never triggers vo="null" / HEVC decoder flush / DV5
            // RPU wipe.
            clearPendingEnterPreDrawListeners();
            final VideoOutput.RetainedSurface reparentedMpvSurface =
                    (playingInline && a.inlinePlayer != null)
                            ? a.inlinePlayer.preserveTextureForReparent()
                            : null;
            try {
                // Detach all reusable subtrees WITHOUT destroying children inside detailsBody,
                // playBtnWrap, synopsisWrap, ratingScroll, or inlineSlot!
                if (inlineSheetRef[0] != null) {
                    inlineSheetRef[0].close(lowerBody);
                }
                detachFromParent(outerStack);
                detachFromParent(stageFrame);
                detachFromParent(inlineSlot);
                detachFromParent(portraitBackdrop);
                if (immersiveBackdrop != null) detachFromParent(immersiveBackdrop);
                detachFromParent(posterHook);
                detachFromParent(scrollView);
                detachFromParent(secondaryScrollView);
                detachFromParent(mainCol);
                detachFromParent(heroStage);
                detachFromParent(heroCopyCol);
                detachFromParent(lowerBody);
                detachFromParent(playBtnWrap);
                detachFromParent(synopsisWrap);
                detachFromParent(loadingState);
                detachFromParent(detailsBody);
                detachFromParent(topNavRow);
                if (inlineSheetRef[0] != null) detachFromParent(inlineSheetRef[0]);

                root.removeAllViews();
                outerStack.removeAllViews();
                stageFrame.removeAllViews();
                mainCol.removeAllViews();
                heroStage.removeAllViews();
                lowerBody.removeAllViews();
                scrollView.removeAllViews();
                secondaryScrollView.removeAllViews();

                // Keep hidden posterHook attached for bitmap resolution & postcard thumbnail lookup
                root.addView(
                        posterHook,
                        new FrameLayout.LayoutParams(posterHook.targetW, posterHook.targetH));

                int safeL = Math.max(0, spec.combinedSafeInsetsPx.left);
                int safeT = Math.max(getStatusBarHeight(a), spec.combinedSafeInsetsPx.top);
                int safeR = Math.max(0, spec.combinedSafeInsetsPx.right);
                int safeB = Math.max(a.navigationBarHeight(), spec.combinedSafeInsetsPx.bottom);
                int hMargin = Math.max(a.dp(16), spec.horizontalMarginPx);

                // Common inline visibility toggles
                final boolean tabletLandTwoPane = isTabletLandscapeTwoPane(spec);
                portraitBackdrop.setInlinePoster(playingInline);
                View inlineDownload = detailsBody.findViewWithTag("inline-episode-download");
                if (inlineDownload != null) {
                    inlineDownload.setVisibility(
                            (playingInline || tabletLandTwoPane) ? View.VISIBLE : View.GONE);
                }
                View castView = synopsisWrap.findViewWithTag("detail-cast-text");
                if (castView instanceof TextView) {
                    boolean hasCast = !TextUtils.isEmpty(((TextView) castView).getText());
                    if (tabletLandTwoPane && hasCast) {
                        castView.setVisibility(View.VISIBLE);
                    }
                }
                View descView = synopsisWrap.findViewWithTag("detail-synopsis-text");
                if (descView instanceof TextView) {
                    TextView dtv = (TextView) descView;
                    if (dtv.getMaxLines() <= 5) {
                        dtv.setMaxLines(tabletLandTwoPane ? 5 : 3);
                    }
                }

                if (kind == DETAIL_KIND_TWO_PANE) {
                    int leftW;
                    int gapW;
                    boolean hasPhysicalHinge =
                            spec.hingeRectPx != null && spec.hingeRectPx.width() > 0;
                    if (hasPhysicalHinge) {
                        leftW = Math.max(a.dp(160), spec.hingeRectPx.left);
                        gapW = Math.max(a.dp(16), spec.hingeRectPx.width());
                    } else {
                        gapW = tabletLandTwoPane ? a.dp(20) : a.dp(16);
                        int primaryW =
                                spec.primaryPanePx != null && spec.primaryPanePx.width() > 0
                                        ? spec.primaryPanePx.width() + safeL
                                        : Math.round((spec.windowWidthPx - gapW) * 0.45f);
                        leftW =
                                Math.max(
                                        a.dp(180),
                                        Math.min(spec.windowWidthPx - a.dp(180) - gapW, primaryW));
                    }
                    int rightW = Math.max(a.dp(160), spec.windowWidthPx - leftW - gapW);

                    LinearLayout twoPaneRow = a.row();
                    twoPaneRow.setTag("detail-two-pane-root");

                    // Left Pane: top = 16:9 mini-player / preview stage; bottom = title, ratings,
                    // primary Play CTA, synopsis & cast/crew.
                    FrameLayout leftPane = new FrameLayout(a);
                    scrollView.setVisibility(View.VISIBLE);
                    scrollView.addView(mainCol, new ScrollView.LayoutParams(-1, -2));

                    int leftPadL = Math.max(hMargin, safeL + a.dp(tabletLandTwoPane ? 16 : 12));
                    int leftPadR = a.dp(tabletLandTwoPane ? 14 : 12);
                    int topSafeForBack = safeT + minTouch + a.dp(14);
                    int leftMediaH =
                            tabletLandTwoPane
                                    ? Math.max(
                                            a.dp(200),
                                            Math.min(
                                                    Math.round(spec.windowHeightPx * 0.50f),
                                                    Math.round(leftW * 9f / 16f) + safeT))
                                    : Math.max(
                                            Math.max(a.dp(180), topSafeForBack + a.dp(96)),
                                            Math.min(
                                                    Math.round(spec.windowHeightPx * 0.56f),
                                                    Math.round(leftW * 9f / 16f) + a.dp(88)));
                    int inlineLeftH =
                            Math.max(
                                    a.dp(150),
                                    Math.min(
                                            Math.round(spec.windowHeightPx * 0.52f),
                                            Math.round(leftW * 9f / 16f) + safeT));

                    if (playingInline) {
                        inlineSlot.setVisibility(View.VISIBLE);
                        mainCol.addView(inlineSlot, new LinearLayout.LayoutParams(-1, inlineLeftH));
                        rebindLiveInlinePlayer(a, inlineSlot, leftW, inlineLeftH, safeT);
                        heroCopyCol.setGravity(Gravity.LEFT);
                        heroCopyCol.setPadding(leftPadL, a.dp(14), leftPadR, a.dp(6));
                        pillsRow.setGravity(Gravity.LEFT);
                        mainCol.addView(heroCopyCol, new LinearLayout.LayoutParams(-1, -2));
                    } else if (tabletLandTwoPane) {
                        // Tablet landscape: clean 16:9 media stage at top-left (swaps in-place into
                        // inline mini-player on play), with title/tags/ratings/synopsis/cast below.
                        inlineSlot.setVisibility(View.GONE);
                        if (immersiveBackdrop != null) {
                            immersiveBackdrop.setVisibility(View.VISIBLE);
                            immersiveBackdrop.configureAppearance(
                                    MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9,
                                    MobileImmersiveBackdropView.SCRIM_NONE,
                                    p.isDark,
                                    portraitBackdrop.currentEffectiveAtmosphereColor(),
                                    reduced);
                            heroStage.addView(
                                    immersiveBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        } else {
                            heroStage.addView(
                                    portraitBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        }
                        mainCol.addView(heroStage, new LinearLayout.LayoutParams(-1, leftMediaH));
                        heroCopyCol.setGravity(Gravity.LEFT);
                        heroCopyCol.setPadding(leftPadL, a.dp(14), leftPadR, a.dp(6));
                        pillsRow.setGravity(Gravity.LEFT);
                        mainCol.addView(heroCopyCol, new LinearLayout.LayoutParams(-1, -2));
                    } else {
                        inlineSlot.setVisibility(View.GONE);
                        if (immersiveBackdrop != null) {
                            immersiveBackdrop.setVisibility(View.VISIBLE);
                            immersiveBackdrop.configureAppearance(
                                    spec.detailHeroPreferLandscapeArt
                                            ? MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9
                                            : MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT,
                                    MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER,
                                    p.isDark,
                                    portraitBackdrop.currentEffectiveAtmosphereColor(),
                                    reduced);
                            heroStage.addView(
                                    immersiveBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        } else {
                            heroStage.addView(
                                    portraitBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        }
                        heroCopyCol.setGravity(Gravity.LEFT);
                        heroCopyCol.setPadding(leftPadL, topSafeForBack, leftPadR, a.dp(14));
                        pillsRow.setGravity(Gravity.LEFT);
                        heroStage.addView(
                                heroCopyCol,
                                new FrameLayout.LayoutParams(
                                        -1, -2, Gravity.BOTTOM | Gravity.LEFT));
                        mainCol.addView(heroStage, new LinearLayout.LayoutParams(-1, leftMediaH));
                    }

                    LinearLayout leftMetaCol = a.vertical();
                    disableClippingCompat(leftMetaCol);
                    leftMetaCol.setPadding(leftPadL, a.dp(10), leftPadR, safeB + a.dp(28));
                    if (ratingScroll.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                        ((LinearLayout.LayoutParams) ratingScroll.getLayoutParams()).gravity =
                                Gravity.LEFT;
                    }

                    playBtnWrap.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                    leftMetaCol.addView(playBtnWrap, new LinearLayout.LayoutParams(-1, -2));

                    LinearLayout.LayoutParams synLp = new LinearLayout.LayoutParams(-1, -2);
                    synLp.topMargin = a.dp(12);
                    leftMetaCol.addView(synopsisWrap, synLp);
                    mainCol.addView(leftMetaCol, new LinearLayout.LayoutParams(-1, -2));

                    leftPane.addView(scrollView, new FrameLayout.LayoutParams(-1, -1));
                    twoPaneRow.addView(leftPane, new LinearLayout.LayoutParams(leftW, -1));

                    // Empty Hinge / Cabin Gap Spacer (with subtle 1px hairline on non-hinged
                    // tablet)
                    FrameLayout hingeSpacer = new FrameLayout(a);
                    hingeSpacer.setTag("detail-hinge-spacer");
                    hingeSpacer.setClickable(false);
                    hingeSpacer.setFocusable(false);
                    if (tabletLandTwoPane && !hasPhysicalHinge) {
                        View dividerLine = new View(a);
                        dividerLine.setBackgroundColor(0x24FFFFFF);
                        FrameLayout.LayoutParams dlp =
                                new FrameLayout.LayoutParams(
                                        MobileTheme.hairlinePx(a), -1, Gravity.CENTER_HORIZONTAL);
                        dlp.topMargin = safeT + a.dp(12);
                        dlp.bottomMargin = safeB + a.dp(16);
                        hingeSpacer.addView(dividerLine, dlp);
                    }
                    twoPaneRow.addView(hingeSpacer, new LinearLayout.LayoutParams(gapW, -1));

                    // Right Pane: Scrollable Routes, Episodes & Download (`detail-episodes`)
                    FrameLayout rightPane = new FrameLayout(a);
                    disableClippingCompat(lowerBody);
                    lowerBody.setBackgroundColor(Color.TRANSPARENT);
                    int rightTopPad =
                            playingInline ? (safeT + a.dp(14)) : (safeT + minTouch + a.dp(14));
                    int rightPadL = a.dp(tabletLandTwoPane ? 8 : 12);
                    int rightPadR = Math.max(hMargin, safeR + a.dp(tabletLandTwoPane ? 18 : 12));
                    lowerBody.setPadding(rightPadL, rightTopPad, rightPadR, safeB + a.dp(32));
                    episodeBleedLeftPx = rightPadL;
                    episodeBleedRightPx = rightPadR;
                    castBleedLeftPx = leftPadL;
                    castBleedRightPx = leftPadR;
                    if (!loadingDetached[0]) {
                        lowerBody.addView(loadingState, new LinearLayout.LayoutParams(-1, -2));
                    }
                    LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(-1, -2);
                    detLp.topMargin = a.dp(4);
                    lowerBody.addView(detailsBody, detLp);
                    secondaryScrollView.addView(lowerBody, new ScrollView.LayoutParams(-1, -2));
                    rightPane.addView(secondaryScrollView, new FrameLayout.LayoutParams(-1, -1));
                    twoPaneRow.addView(rightPane, new LinearLayout.LayoutParams(rightW, -1));

                    root.addView(twoPaneRow, new FrameLayout.LayoutParams(-1, -1));

                    // Top nav bar spans full width with empty flexible spacer over hinge
                    FrameLayout.LayoutParams navLp =
                            new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
                    navLp.setMargins(
                            Math.max(a.dp(16), safeL + a.dp(8)),
                            safeT + a.dp(6),
                            Math.max(a.dp(16), safeR + a.dp(8)),
                            0);
                    topNavRow.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                    root.addView(topNavRow, navLp);

                    a.scroll = secondaryScrollView;
                    lastHeroStageWidthPx = leftW;
                    lastHeroStageHeightPx = playingInline ? inlineLeftH : leftMediaH;
                    lastHeroCopyBaseLeftPad = leftPadL;
                    lastHeroCopyBaseRightPad = leftPadR;
                    lastHeroCentered = false;
                    // All two-pane detail postures share the dark poster-diffused cinema surface.
                    lastHeroDarkBackdrop = true;
                    int twoPaneTitleMaxH =
                            (playingInline || tabletLandTwoPane)
                                    ? spec.detailHeroTitleMaxHeightPx
                                    : Math.min(
                                            spec.detailHeroTitleMaxHeightPx,
                                            Math.max(
                                                    a.dp(40),
                                                    leftMediaH - topSafeForBack - a.dp(44)));
                    configureDetailTitle(
                            Math.min(
                                    spec.detailHeroTitleMaxWidthPx,
                                    Math.max(a.dp(120), leftW - leftPadL - leftPadR)),
                            twoPaneTitleMaxH,
                            false,
                            lastHeroDarkBackdrop,
                            p.isDark,
                            spec.fontScale,
                            reduced);
                } else if (kind == DETAIL_KIND_TABLETOP) {
                    int topH =
                            spec.hingeRectPx != null && spec.hingeRectPx.top > 0
                                    ? spec.hingeRectPx.top
                                    : Math.max(a.dp(180), spec.detailTopMediaPaneHeightPx);
                    int hingeH =
                            spec.hingeRectPx != null && spec.hingeRectPx.height() > 0
                                    ? spec.hingeRectPx.height()
                                    : a.dp(16);
                    int botH = Math.max(a.dp(160), spec.windowHeightPx - topH - hingeH);

                    LinearLayout tabletopCol = a.vertical();
                    tabletopCol.setTag("detail-tabletop-root");

                    // Top Pane strictly above horizontal hinge: clean artwork OR live inlineSlot
                    FrameLayout topMediaPane = new FrameLayout(a);
                    if (playingInline) {
                        inlineSlot.setVisibility(View.VISIBLE);
                        topMediaPane.addView(inlineSlot, new FrameLayout.LayoutParams(-1, -1));
                        rebindLiveInlinePlayer(a, inlineSlot, spec.windowWidthPx, topH, 0);
                    } else {
                        inlineSlot.setVisibility(View.GONE);
                        if (immersiveBackdrop != null) {
                            immersiveBackdrop.setVisibility(View.VISIBLE);
                            immersiveBackdrop.configureAppearance(
                                    MobileImmersiveBackdropView.MODE_TABLETOP_TOP_MEDIA,
                                    MobileImmersiveBackdropView.SCRIM_NONE,
                                    p.isDark,
                                    portraitBackdrop.currentEffectiveAtmosphereColor(),
                                    reduced);
                            heroStage.addView(
                                    immersiveBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        } else {
                            heroStage.addView(
                                    portraitBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        }
                        topMediaPane.addView(heroStage, new FrameLayout.LayoutParams(-1, -1));
                    }
                    FrameLayout.LayoutParams navLp =
                            new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
                    navLp.setMargins(
                            Math.max(a.dp(16), safeL + a.dp(8)),
                            safeT + a.dp(6),
                            Math.max(a.dp(16), safeR + a.dp(8)),
                            0);
                    topNavRow.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                    topMediaPane.addView(topNavRow, navLp);
                    tabletopCol.addView(topMediaPane, new LinearLayout.LayoutParams(-1, topH));

                    // Empty Horizontal Hinge Spacer
                    View hingeSpacer = new View(a);
                    hingeSpacer.setTag("detail-hinge-spacer");
                    hingeSpacer.setClickable(false);
                    hingeSpacer.setFocusable(false);
                    tabletopCol.addView(hingeSpacer, new LinearLayout.LayoutParams(-1, hingeH));

                    // Bottom Pane strictly below hinge: scrollable Title + CTA + Ratings + Synopsis
                    // +
                    // Routes/Episodes
                    FrameLayout bottomPane = new FrameLayout(a);
                    int botPadL = Math.max(hMargin, safeL + a.dp(12));
                    int botPadR = Math.max(hMargin, safeR + a.dp(12));
                    disableClippingCompat(lowerBody);
                    lowerBody.setBackgroundColor(Color.TRANSPARENT);
                    lowerBody.setPadding(botPadL, a.dp(14), botPadR, safeB + a.dp(28));
                    episodeBleedLeftPx = botPadL;
                    episodeBleedRightPx = botPadR;
                    castBleedLeftPx = botPadL;
                    castBleedRightPx = botPadR;

                    heroCopyCol.setGravity(
                            spec.detailHeroTitleCentered
                                    ? Gravity.CENTER_HORIZONTAL
                                    : Gravity.LEFT);
                    heroCopyCol.setPadding(0, 0, 0, a.dp(10));
                    pillsRow.setGravity(
                            spec.detailHeroTitleCentered ? Gravity.CENTER : Gravity.LEFT);
                    if (ratingScroll.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                        ((LinearLayout.LayoutParams) ratingScroll.getLayoutParams()).gravity =
                                spec.detailHeroTitleCentered
                                        ? Gravity.CENTER_HORIZONTAL
                                        : Gravity.LEFT;
                    }
                    lowerBody.addView(heroCopyCol, new LinearLayout.LayoutParams(-1, -2));

                    playBtnWrap.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                    lowerBody.addView(playBtnWrap, new LinearLayout.LayoutParams(-1, -2));

                    LinearLayout.LayoutParams synLp = new LinearLayout.LayoutParams(-1, -2);
                    synLp.topMargin = a.dp(12);
                    lowerBody.addView(synopsisWrap, synLp);

                    if (!loadingDetached[0]) {
                        lowerBody.addView(loadingState, new LinearLayout.LayoutParams(-1, -2));
                    }
                    LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(-1, -2);
                    detLp.topMargin = a.dp(14);
                    lowerBody.addView(detailsBody, detLp);

                    secondaryScrollView.addView(lowerBody, new ScrollView.LayoutParams(-1, -2));
                    bottomPane.addView(secondaryScrollView, new FrameLayout.LayoutParams(-1, -1));
                    tabletopCol.addView(bottomPane, new LinearLayout.LayoutParams(-1, botH));

                    root.addView(tabletopCol, new FrameLayout.LayoutParams(-1, -1));
                    a.scroll = secondaryScrollView;

                    lastHeroStageWidthPx = spec.windowWidthPx;
                    lastHeroStageHeightPx = topH;
                    lastHeroCopyBaseLeftPad = botPadL;
                    lastHeroCopyBaseRightPad = botPadR;
                    lastHeroCentered = spec.detailHeroTitleCentered;
                    lastHeroDarkBackdrop = true;
                    configureDetailTitle(
                            Math.min(
                                    spec.detailHeroTitleMaxWidthPx,
                                    Math.max(a.dp(140), spec.windowWidthPx - botPadL - botPadR)),
                            spec.detailHeroTitleMaxHeightPx,
                            spec.detailHeroTitleCentered,
                            true,
                            p.isDark,
                            spec.fontScale,
                            reduced);
                } else {
                    // Single-column Portrait, Tablet Portrait Left-Reveal, or Tablet Landscape 16:9
                    boolean wideTablet =
                            kind == DETAIL_KIND_TABLET_LANDSCAPE
                                    || kind == DETAIL_KIND_TABLET_PORTRAIT;
                    boolean centered = !wideTablet && spec.detailHeroTitleCentered;
                    int heroH = Math.max(a.dp(220), spec.detailHeroHeightPx);
                    int padL = Math.max(hMargin, safeL + a.dp(16));
                    int padR = Math.max(hMargin, safeR + a.dp(16));

                    outerStack.addView(inlineSlot, new LinearLayout.LayoutParams(-1, -2));
                    outerStack.addView(stageFrame, new LinearLayout.LayoutParams(-1, 0, 1f));
                    root.addView(outerStack, new FrameLayout.LayoutParams(-1, -1));

                    // Backdrop Layer: on wide tablets, MobileImmersiveBackdropView inside
                    // heroStage owns the full sharp hero backdrop; keep PortraitBackdropView
                    // GONE (still attached for return-transition tag lookup) so its 84x126
                    // box-blurred layer never peeks behind or wastes GPU work.
                    stageFrame.setBackgroundColor(portraitBackdrop.currentDeepFloorColor());
                    portraitBackdrop.setVisibility(
                            wideTablet && immersiveBackdrop != null ? View.GONE : View.VISIBLE);
                    stageFrame.addView(portraitBackdrop, new FrameLayout.LayoutParams(-1, -1));
                    if (immersiveBackdrop != null) {
                        int initDisp =
                                spec.detailHeroPreferLandscapeArt
                                        ? MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9
                                        : MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                        int initScrim =
                                centered
                                        ? MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER
                                        : MobileImmersiveBackdropView.SCRIM_LEFT_NARRATIVE;
                        immersiveBackdrop.configureAppearance(
                                initDisp,
                                initScrim,
                                p.isDark,
                                portraitBackdrop.currentEffectiveAtmosphereColor(),
                                reduced);
                        if (wideTablet) {
                            immersiveBackdrop.setVisibility(View.VISIBLE);
                            heroStage.addView(
                                    immersiveBackdrop, new FrameLayout.LayoutParams(-1, -1));
                        } else {
                            // On portrait phones, keep immersiveBackdrop attached (INVISIBLE) so
                            // MobilePosterTransition can read its HD bitmap while
                            // PortraitBackdropView
                            // renders one unified full-screen canvas with zero clip seam at
                            // y=heroH.
                            immersiveBackdrop.setVisibility(View.INVISIBLE);
                            stageFrame.addView(
                                    immersiveBackdrop,
                                    new FrameLayout.LayoutParams(-1, heroH, Gravity.TOP));
                        }
                    }
                    portraitBackdrop.setActiveHeroHeightPx(wideTablet ? heroH : (heroH + a.dp(24)));

                    // Hero Copy Column
                    heroCopyCol.setGravity(centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);
                    heroCopyCol.setPadding(padL, 0, padR, a.dp(wideTablet ? 22 : 24));
                    pillsRow.setGravity(centered ? Gravity.CENTER : Gravity.LEFT);
                    if (ratingScroll.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                        ((LinearLayout.LayoutParams) ratingScroll.getLayoutParams()).gravity =
                                centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT;
                    }
                    heroStage.addView(
                            heroCopyCol,
                            new FrameLayout.LayoutParams(
                                    -1,
                                    -2,
                                    Gravity.BOTTOM
                                            | (centered
                                                    ? Gravity.CENTER_HORIZONTAL
                                                    : Gravity.LEFT)));

                    // Tablet Landscape 16:9 embeds Play CTA left-aligned in the stage hero when not
                    // playing inline
                    boolean embedPlayInHero =
                            kind == DETAIL_KIND_TABLET_LANDSCAPE && !playingInline;
                    if (embedPlayInHero) {
                        playBtnWrap.setVisibility(View.VISIBLE);
                        LinearLayout.LayoutParams heroPlayLp =
                                new LinearLayout.LayoutParams(
                                        Math.min(
                                                a.dp(340),
                                                Math.max(
                                                        a.dp(200), spec.detailHeroTitleMaxWidthPx)),
                                        -2);
                        heroPlayLp.topMargin = a.dp(14);
                        heroCopyCol.addView(playBtnWrap, heroPlayLp);
                    }

                    // Keep readable line lengths on a wide tablet; under the hero the
                    // metadata and episode browser can share the same vertical viewport.
                    int edgeLeft = padL;
                    int edgeRight = padR;
                    int rawInner = Math.max(0, spec.windowWidthPx - edgeLeft - edgeRight);
                    int extra =
                            wideTablet && !playingInline
                                    ? Math.max(
                                            0,
                                            rawInner
                                                    - a.dp(
                                                            MobileLargeScreenPolicy
                                                                    .DETAIL_CONTENT_MAX_DP))
                                    : 0;
                    int bodyLeft = edgeLeft + extra / 2;
                    int bodyRight = edgeRight + extra - extra / 2;
                    boolean splitBody =
                            wideTablet
                                    && !playingInline
                                    && MobileLargeScreenPolicy.splitDetailContent(
                                            (spec.windowWidthPx - bodyLeft - bodyRight)
                                                    / spec.density,
                                            spec.fontScale);
                    LinearLayout detailMeta = lowerBody;
                    LinearLayout detailEpisodes = lowerBody;
                    if (splitBody) {
                        LinearLayout bodyLanes = a.row();
                        bodyLanes.setTag("detail-tablet-content-columns");
                        bodyLanes.setBaselineAligned(false);
                        bodyLanes.setGravity(Gravity.TOP);
                        disableClippingCompat(bodyLanes);
                        detailMeta = a.vertical();
                        detailEpisodes = a.vertical();
                        disableClippingCompat(detailMeta);
                        disableClippingCompat(detailEpisodes);
                        LinearLayout.LayoutParams metaLp =
                                new LinearLayout.LayoutParams(0, -2, 0.36f);
                        metaLp.rightMargin = a.dp(28);
                        bodyLanes.addView(detailMeta, metaLp);
                        bodyLanes.addView(
                                detailEpisodes, new LinearLayout.LayoutParams(0, -2, 0.64f));
                        lowerBody.addView(bodyLanes, new LinearLayout.LayoutParams(-1, -2));
                    }

                    // Full-height poster-color canvas: keep lowerBody transparent while browsing so
                    // the poster's lower-edge hue extends seamlessly all the way to the bottom edge
                    // (never washing out to stark theme white); in inline mini-player mode match
                    // the
                    // same deep poster floor for a zero-flash morph.
                    final int deepPosterSurface =
                            portraitBackdrop != null
                                    ? portraitBackdrop.currentDeepFloorColor()
                                    : 0xFF0E1118;
                    if (playingInline) {
                        lowerBody.setBackgroundColor(deepPosterSurface);
                    } else {
                        lowerBody.setBackgroundColor(Color.TRANSPARENT);
                    }
                    disableClippingCompat(lowerBody);
                    lowerBody.setPadding(
                            bodyLeft,
                            playingInline ? a.dp(4) : a.dp(10),
                            bodyRight,
                            safeB + a.dp(40));
                    if (splitBody) {
                        castBleedLeftPx = bodyLeft;
                        castBleedRightPx = 0;
                        episodeBleedLeftPx = 0;
                        episodeBleedRightPx = bodyRight;
                    } else {
                        castBleedLeftPx = bodyLeft;
                        castBleedRightPx = bodyRight;
                        episodeBleedLeftPx = bodyLeft;
                        episodeBleedRightPx = bodyRight;
                    }

                    if (!embedPlayInHero) {
                        playBtnWrap.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                        detailMeta.addView(playBtnWrap, new LinearLayout.LayoutParams(-1, -2));
                    }

                    LinearLayout.LayoutParams synLp = new LinearLayout.LayoutParams(-1, -2);
                    synLp.topMargin = a.dp(14);
                    if (!playingInline) {
                        detailMeta.addView(synopsisWrap, synLp);
                    }

                    if (!loadingDetached[0]) {
                        detailEpisodes.addView(loadingState, new LinearLayout.LayoutParams(-1, -2));
                    }

                    LinearLayout.LayoutParams detailsLp = new LinearLayout.LayoutParams(-1, -2);
                    detailsLp.topMargin = playingInline || splitBody ? 0 : a.dp(16);
                    detailEpisodes.addView(detailsBody, detailsLp);

                    if (playingInline) {
                        lowerBody.addView(synopsisWrap, synLp);
                    }

                    mainCol.addView(heroStage, new LinearLayout.LayoutParams(-1, heroH));
                    LinearLayout.LayoutParams lowerLp = new LinearLayout.LayoutParams(-1, -2);
                    lowerLp.topMargin = wideTablet ? 0 : -a.dp(16);
                    scrollView.addView(mainCol, new ScrollView.LayoutParams(-1, -2));
                    stageFrame.addView(scrollView, new FrameLayout.LayoutParams(-1, -1));

                    if (playingInline) {
                        inlineSlot.setVisibility(View.VISIBLE);
                        int targetInlineW = spec.windowWidthPx;
                        int targetInlineH =
                                Math.max(
                                        a.dp(180),
                                        Math.min(
                                                Math.round(spec.windowHeightPx * 0.48f),
                                                Math.round(targetInlineW * 9f / 16f) + safeT));
                        rebindLiveInlinePlayer(a, inlineSlot, targetInlineW, targetInlineH, safeT);
                        beforeInlineScroll[0] = Math.max(beforeInlineScroll[0], savedPrimaryY);
                        scrollView.setVisibility(View.GONE);
                        if (inlineSheetRef[0] == null) {
                            inlineSheetRef[0] = new InlineDetailSheet(a, posterTitle);
                        }
                        inlineSheetRef[0].setSurfaceColor(deepPosterSurface);
                        final View companionHeader =
                                buildHarmonyMiniCompanionHeader(
                                        a, activeSiteRef[0], activeVideoRef[0], favTopBtn);
                        inlineSheetRef[0].setCompanionHeader(companionHeader);
                        applyInlineSheetPosture(inlineSheetRef[0], spec);
                        stageFrame.addView(inlineSheetRef[0], new FrameLayout.LayoutParams(-1, -1));
                        if (enteringInline && !reduced && capturedPlayOrigin) {
                            inlineSheetRef[0].setEntranceOriginY(
                                    Math.max(a.dp(72), capturedPlayTopY - targetInlineH));
                        }
                        inlineSheetRef[0].open(lowerBody, enteringInline && !reduced);
                        if (enteringInline && !reduced && capturedTitleOrigin) {
                            final View miniArtTarget =
                                    companionHeader.findViewWithTag(
                                            "mini-companion-artistic-title");
                            final View morphTitleTarget =
                                    miniArtTarget != null
                                            ? miniArtTarget
                                            : companionHeader.findViewWithTag(
                                                    "mini-companion-title");
                            if (morphTitleTarget != null) {
                                final android.view.ViewTreeObserver.OnPreDrawListener
                                        titleListener =
                                                new android.view.ViewTreeObserver
                                                        .OnPreDrawListener() {
                                                    @Override
                                                    public boolean onPreDraw() {
                                                        morphTitleTarget
                                                                .getViewTreeObserver()
                                                                .removeOnPreDrawListener(this);
                                                        if (pendingTitlePreDraw == this) {
                                                            pendingTitlePreDraw = null;
                                                            pendingTitlePreDrawView = null;
                                                        }
                                                        if (!lastPlayingInline
                                                                || inlineSlot.getVisibility()
                                                                        != View.VISIBLE) {
                                                            return true;
                                                        }
                                                        int dw = morphTitleTarget.getWidth();
                                                        int dh = morphTitleTarget.getHeight();
                                                        if (dw <= 0 || dh <= 0) return true;
                                                        int[] destLoc = new int[2];
                                                        morphTitleTarget.getLocationInWindow(
                                                                destLoc);
                                                        float destCx = destLoc[0] + dw * 0.5f;
                                                        float destCy = destLoc[1] + dh * 0.5f;
                                                        float dx = capturedTitleCenterX - destCx;
                                                        float dy = capturedTitleCenterY - destCy;
                                                        float rawScale =
                                                                Math.min(
                                                                        capturedTitleW / (float) dw,
                                                                        capturedTitleH
                                                                                / (float) dh);
                                                        float startScale =
                                                                Math.max(
                                                                        1.18f,
                                                                        Math.min(1.92f, rawScale));
                                                        morphTitleTarget.animate().cancel();
                                                        morphTitleTarget.setPivotX(dw * 0.5f);
                                                        morphTitleTarget.setPivotY(dh * 0.5f);
                                                        morphTitleTarget.setTranslationX(dx);
                                                        morphTitleTarget.setTranslationY(dy);
                                                        morphTitleTarget.setScaleX(startScale);
                                                        morphTitleTarget.setScaleY(startScale);
                                                        morphTitleTarget.setLayerType(
                                                                View.LAYER_TYPE_HARDWARE, null);
                                                        UiCompat.postOnAnimation(
                                                                morphTitleTarget,
                                                                () ->
                                                                        morphTitleTarget
                                                                                .animate()
                                                                                .translationX(0f)
                                                                                .translationY(0f)
                                                                                .scaleX(1f)
                                                                                .scaleY(1f)
                                                                                .setDuration(
                                                                                        InlineDetailSheet
                                                                                                .ENTRANCE_MORPH_DURATION_MS)
                                                                                .setInterpolator(
                                                                                        createDetailMorphInterpolator())
                                                                                .withEndAction(
                                                                                        () ->
                                                                                                morphTitleTarget
                                                                                                        .setLayerType(
                                                                                                                View
                                                                                                                        .LAYER_TYPE_NONE,
                                                                                                                null))
                                                                                .start());
                                                        return true;
                                                    }
                                                };
                                pendingTitlePreDraw = titleListener;
                                pendingTitlePreDrawView = morphTitleTarget;
                                morphTitleTarget
                                        .getViewTreeObserver()
                                        .addOnPreDrawListener(titleListener);
                            }
                        }
                        if (rebindArtworkAndLogo != null) {
                            rebindArtworkAndLogo.run();
                        }
                        a.scroll = inlineSheetRef[0].contentScroll;
                    } else {
                        inlineSlot.setVisibility(View.GONE);
                        mainCol.addView(lowerBody, lowerLp);
                        scrollView.setVisibility(View.VISIBLE);
                        a.scroll = scrollView;
                    }

                    FrameLayout.LayoutParams topNavLp =
                            new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
                    topNavLp.setMargins(
                            Math.max(a.dp(16), safeL + a.dp(8)),
                            safeT + a.dp(8),
                            Math.max(a.dp(16), safeR + a.dp(8)),
                            0);
                    topNavRow.setVisibility(playingInline ? View.GONE : View.VISIBLE);
                    stageFrame.addView(topNavRow, topNavLp);

                    lastHeroStageWidthPx = spec.windowWidthPx;
                    lastHeroStageHeightPx = heroH;
                    lastHeroCopyBaseLeftPad = padL;
                    lastHeroCopyBaseRightPad = padR;
                    lastHeroCentered = centered;
                    lastHeroDarkBackdrop = true;
                    configureDetailTitle(
                            Math.min(
                                    spec.detailHeroTitleMaxWidthPx,
                                    Math.max(a.dp(140), spec.windowWidthPx - padL - padR)),
                            spec.detailHeroTitleMaxHeightPx,
                            centered,
                            true,
                            p.isDark,
                            spec.fontScale,
                            reduced);
                    syncAmbientRightClearance();
                }
            } finally {
                if (reparentedMpvSurface != null) {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        a.inlinePlayer.restoreTextureAfterReparent(reparentedMpvSurface);
                    } else {
                        reparentedMpvSurface.releaseIfUnconsumed();
                    }
                }
            }

            if (rebindArtworkAndLogo != null) {
                rebindArtworkAndLogo.run();
            }
            syncCinemaBackdropSurfaces();
            syncHorizontalStripsBleed();

            // Deliberate, tactile Detail <-> Inline Mini-Player 120Hz GPU choreography:
            // anchored via OnPreDrawListener + postOnAnimation so player surface attachment never
            // steals frames from the 540ms top-down player unfold + 560ms lower sheet bloom.
            if (!reduced) {
                final int fallbackWindowW = spec.windowWidthPx;
                if (enteringInline && inlineSlot.getVisibility() == View.VISIBLE) {
                    inlineSlot.animate().cancel();
                    inlineSlot.setAlpha(0.24f);
                    final android.view.ViewTreeObserver.OnPreDrawListener slotListener =
                            new android.view.ViewTreeObserver.OnPreDrawListener() {
                                @Override
                                public boolean onPreDraw() {
                                    inlineSlot.getViewTreeObserver().removeOnPreDrawListener(this);
                                    if (pendingInlineSlotPreDraw == this) {
                                        pendingInlineSlotPreDraw = null;
                                    }
                                    if (!lastPlayingInline
                                            || inlineSlot.getVisibility() != View.VISIBLE) {
                                        inlineSlot.setAlpha(1f);
                                        inlineSlot.setTranslationY(0f);
                                        inlineSlot.setScaleX(1f);
                                        inlineSlot.setScaleY(1f);
                                        return true;
                                    }
                                    int iw =
                                            inlineSlot.getWidth() > 0
                                                    ? inlineSlot.getWidth()
                                                    : fallbackWindowW;
                                    int ih =
                                            inlineSlot.getHeight() > 0
                                                    ? inlineSlot.getHeight()
                                                    : a.dp(220);
                                    inlineSlot.setPivotX(iw * 0.5f);
                                    inlineSlot.setPivotY(0f);
                                    inlineSlot.setAlpha(0.24f);
                                    inlineSlot.setTranslationY(-Math.max(a.dp(40), ih * 0.28f));
                                    inlineSlot.setScaleX(0.96f);
                                    inlineSlot.setScaleY(0.20f);
                                    inlineSlot.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                                    UiCompat.postOnAnimation(
                                            inlineSlot,
                                            () ->
                                                    inlineSlot
                                                            .animate()
                                                            .alpha(1f)
                                                            .translationY(0f)
                                                            .scaleX(1f)
                                                            .scaleY(1f)
                                                            .setDuration(
                                                                    DETAIL_INLINE_MORPH_DURATION_MS)
                                                            .setInterpolator(
                                                                    createDetailMorphInterpolator())
                                                            .withEndAction(
                                                                    () ->
                                                                            inlineSlot.setLayerType(
                                                                                    View
                                                                                            .LAYER_TYPE_NONE,
                                                                                    null))
                                                            .start());
                                    return true;
                                }
                            };
                    pendingInlineSlotPreDraw = slotListener;
                    inlineSlot.getViewTreeObserver().addOnPreDrawListener(slotListener);
                } else if (exitingInline) {
                    heroStage.animate().cancel();
                    heroStage.setAlpha(0.40f);
                    heroStage.setTranslationY(-a.dp(18));
                    heroStage
                            .animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(380L)
                            .setInterpolator(createDetailMorphInterpolator())
                            .start();

                    lowerBody.animate().cancel();
                    lowerBody.setAlpha(0.60f);
                    lowerBody.setTranslationY(a.dp(24));
                    lowerBody
                            .animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(380L)
                            .setInterpolator(createDetailMorphInterpolator())
                            .start();

                    if (topNavRow.getVisibility() == View.VISIBLE) {
                        topNavRow.animate().cancel();
                        topNavRow.setAlpha(0f);
                        topNavRow.setTranslationY(-a.dp(14));
                        topNavRow
                                .animate()
                                .alpha(1f)
                                .translationY(0f)
                                .setDuration(320L)
                                .setInterpolator(createDetailMorphInterpolator())
                                .start();
                    }
                } else {
                    inlineSlot.animate().cancel();
                    inlineSlot.setAlpha(1f);
                    inlineSlot.setTranslationY(0f);
                    inlineSlot.setScaleX(1f);
                    inlineSlot.setScaleY(1f);
                    if (inlineSlot.getLayerType() != View.LAYER_TYPE_NONE) {
                        inlineSlot.setLayerType(View.LAYER_TYPE_NONE, null);
                    }
                    if (!playingInline) {
                        heroStage.animate().cancel();
                        heroStage.setAlpha(1f);
                        heroStage.setTranslationY(0f);
                        lowerBody.animate().cancel();
                        lowerBody.setAlpha(1f);
                        lowerBody.setTranslationY(0f);
                        topNavRow.animate().cancel();
                        topNavRow.setAlpha(1f);
                        topNavRow.setTranslationY(0f);
                    }
                }
            } else {
                inlineSlot.animate().cancel();
                inlineSlot.setAlpha(1f);
                inlineSlot.setTranslationY(0f);
                inlineSlot.setScaleX(1f);
                inlineSlot.setScaleY(1f);
                heroStage.animate().cancel();
                heroStage.setAlpha(1f);
                heroStage.setTranslationY(0f);
                lowerBody.animate().cancel();
                lowerBody.setAlpha(1f);
                lowerBody.setTranslationY(0f);
                topNavRow.animate().cancel();
                topNavRow.setAlpha(1f);
                topNavRow.setTranslationY(0f);
            }

            // Track and restore active ScrollView position cleanly after layout pass
            final ScrollView targetScroll =
                    (a.scroll instanceof ScrollView) ? (ScrollView) a.scroll : scrollView;
            activeScrollView = targetScroll;
            if (savedScrollY > 0 && targetScroll != null) {
                targetScroll.post(() -> targetScroll.scrollTo(0, savedScrollY));
            }
        }

        private void clearPendingEnterPreDrawListeners() {
            if (pendingInlineSlotPreDraw != null) {
                try {
                    inlineSlot
                            .getViewTreeObserver()
                            .removeOnPreDrawListener(pendingInlineSlotPreDraw);
                } catch (Throwable ignored) {
                }
                pendingInlineSlotPreDraw = null;
                inlineSlot.animate().cancel();
                inlineSlot.setAlpha(1f);
                inlineSlot.setTranslationY(0f);
                inlineSlot.setScaleX(1f);
                inlineSlot.setScaleY(1f);
                if (inlineSlot.getLayerType() != View.LAYER_TYPE_NONE) {
                    inlineSlot.setLayerType(View.LAYER_TYPE_NONE, null);
                }
            }
            if (pendingTitlePreDraw != null && pendingTitlePreDrawView != null) {
                View target = pendingTitlePreDrawView;
                try {
                    target.getViewTreeObserver().removeOnPreDrawListener(pendingTitlePreDraw);
                } catch (Throwable ignored) {
                }
                pendingTitlePreDraw = null;
                pendingTitlePreDrawView = null;
                target.animate().cancel();
                target.setTranslationX(0f);
                target.setTranslationY(0f);
                target.setScaleX(1f);
                target.setScaleY(1f);
            }
        }

        private void updateTopChromeTouchTargets(int minTouchPx) {
            if (backBtn != null) {
                ViewGroup.LayoutParams lp = backBtn.getLayoutParams();
                if (lp != null) {
                    lp.width = minTouchPx;
                    lp.height = minTouchPx;
                    backBtn.setLayoutParams(lp);
                }
                backBtn.setMinimumWidth(minTouchPx);
                backBtn.setMinimumHeight(minTouchPx);
            }
            if (sourceTopPill != null) {
                ViewGroup.LayoutParams lp = sourceTopPill.getLayoutParams();
                if (lp != null) {
                    lp.height = minTouchPx;
                    sourceTopPill.setLayoutParams(lp);
                }
                sourceTopPill.setMinimumHeight(minTouchPx);
            }
            if (rightActionPill != null) {
                ViewGroup.LayoutParams lp = rightActionPill.getLayoutParams();
                if (lp != null) {
                    lp.height = minTouchPx;
                    rightActionPill.setLayoutParams(lp);
                }
                rightActionPill.setMinimumHeight(minTouchPx);
            }
            if (downloadTopBtn != null) {
                ViewGroup.LayoutParams lp = downloadTopBtn.getLayoutParams();
                if (lp != null) {
                    lp.width = minTouchPx;
                    lp.height = minTouchPx;
                    downloadTopBtn.setLayoutParams(lp);
                }
                downloadTopBtn.setMinimumWidth(minTouchPx);
                downloadTopBtn.setMinimumHeight(minTouchPx);
            }
            if (favTopBtn != null) {
                ViewGroup.LayoutParams lp = favTopBtn.getLayoutParams();
                if (lp != null) {
                    lp.width = minTouchPx;
                    lp.height = minTouchPx;
                    favTopBtn.setLayoutParams(lp);
                }
                favTopBtn.setMinimumWidth(minTouchPx);
                favTopBtn.setMinimumHeight(minTouchPx);
            }
            if (playBtnWrap != null) {
                View playBtnView = playBtnWrap.findViewWithTag("detail-play");
                if (playBtnView != null) {
                    ViewGroup.LayoutParams lp = playBtnView.getLayoutParams();
                    if (lp != null && lp.height != minTouchPx) {
                        lp.height = minTouchPx;
                        playBtnView.setLayoutParams(lp);
                    }
                    playBtnView.setMinimumHeight(minTouchPx);
                }
            }
        }

        private void configureDetailTitle(
                int maxW,
                int maxH,
                boolean centered,
                boolean darkBackdrop,
                boolean darkTheme,
                float fontScale,
                boolean reducedMotion) {
            lastTitleMaxWidthPx = Math.max(a.dp(120), maxW);
            if (artisticTitleView != null) {
                artisticTitleView.configureLayout(
                        lastTitleMaxWidthPx,
                        Math.max(a.dp(32), maxH),
                        centered,
                        darkBackdrop,
                        darkTheme,
                        fontScale,
                        reducedMotion);
            } else if (titleView != null) {
                titleView.setGravity(centered ? Gravity.CENTER : Gravity.LEFT);
                titleView.setTextColor(darkBackdrop ? Color.WHITE : MobileTheme.of(a).textPrimary);
                if (darkBackdrop) {
                    titleView.setShadowLayer(a.dp(12), 0, a.dp(3), 0xB3000000);
                } else {
                    titleView.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
                }
            }
            applyHeroPillsTheme(a, pillsRow, darkBackdrop);
        }
    }

    static volatile boolean userExplicitlySwitchedLine;

    static void resetDetailSelectionState() {
        selectedEpisodeLine = "";
        selectedEpisodeLineId = "";
        selectedEpisodeLineIndex = -1;
        selectedEpisodeIndex = -1;
        userSelectedDetailTarget = false;
        userExplicitlySwitchedLine = false;
        awaitingExplicitReselection = false;
        activeDetailLineIndex = -1;
        activeDetailPage = 0;
        SELECTION_STATES.clear();
    }

    private static boolean isMobileDetailScreen(MainActivity.Screen cur) {
        if (cur == null) return false;
        try {
            return cur.mobileDetail;
        } catch (NoSuchFieldError ignored) {
            return false;
        }
    }

    static boolean wasLineExplicitlyChosenByUser(MainActivity a, Cms.Line line) {
        final MainActivity.Screen cur = a == null ? null : a.current;
        if (cur == null || line == null) return false;
        if (cur.player) return !a.historyFallbackInFlight;
        return wasLineExplicitlyChosenByUser(false, false, isMobileDetailScreen(cur), line);
    }

    static boolean wasLineExplicitlyChosenByUser(
            boolean onPlayerScreen,
            boolean historyFallbackInFlight,
            boolean onMobileDetail,
            Cms.Line line) {
        if (line == null) return false;
        if (onPlayerScreen) return !historyFallbackInFlight;
        if (!onMobileDetail || !userExplicitlySwitchedLine) return false;
        return matchesSelectedEpisodeLine(-1, line);
    }

    private static boolean matchesSelectedEpisodeLine(int lineIndex, Cms.Line line) {
        if (line == null) return false;
        String candId = line.lineId();
        if (!selectedEpisodeLineId.isEmpty() && !candId.isEmpty()) {
            return selectedEpisodeLineId.equals(candId);
        }
        if (lineIndex >= 0 && selectedEpisodeLineIndex >= 0) {
            return selectedEpisodeLineIndex == lineIndex;
        }
        return Objects.equals(line.name, selectedEpisodeLine);
    }

    static int findLineIndexByStableIdentity(
            List<Cms.Line> lines,
            Cms.Line prevActiveLine,
            String prevActiveLineId,
            String prevActiveRawName,
            Cms.Episode prevSelectedEp) {
        if (lines == null || lines.isEmpty()) return -1;
        if (prevActiveLineId != null && !prevActiveLineId.isEmpty()) {
            for (int i = 0; i < lines.size(); i++) {
                Cms.Line cand = lines.get(i);
                if (cand != null && prevActiveLineId.equals(cand.lineId())) {
                    return i;
                }
            }
            // Stable lineId was explicitly known and is no longer present (e.g. line was hidden).
            return -1;
        }
        if (prevActiveLine != null) {
            int refIdx = lines.indexOf(prevActiveLine);
            if (refIdx >= 0) return refIdx;
        }
        if (prevSelectedEp != null) {
            for (int i = 0; i < lines.size(); i++) {
                Cms.Line cand = lines.get(i);
                if (cand != null
                        && cand.episodes != null
                        && cand.episodes.contains(prevSelectedEp)) {
                    return i;
                }
            }
        }
        if (prevActiveRawName != null && !prevActiveRawName.isEmpty()) {
            for (int i = 0; i < lines.size(); i++) {
                Cms.Line cand = lines.get(i);
                if (cand != null && prevActiveRawName.equals(cand.rawName())) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static void openLineManagementSheet(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line targetLineToManage,
            int fallbackLineIndex,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        final int prevLineIdx = resolveCurrentDetailLineIndex(a, video, fallbackLineIndex);
        final Cms.Line prevActiveLine =
                (video != null
                                && video.lines != null
                                && prevLineIdx >= 0
                                && prevLineIdx < video.lines.size())
                        ? video.lines.get(prevLineIdx)
                        : null;
        final String prevActiveLineId = prevActiveLine != null ? prevActiveLine.lineId() : "";
        final String prevActiveRawName = prevActiveLine != null ? prevActiveLine.rawName() : "";
        final int prevPage = resolveCurrentDetailPageIndex(a, video, prevLineIdx, activeDetailPage);
        final Cms.Episode prevSelectedEp =
                (prevActiveLine != null
                                && prevActiveLine.episodes != null
                                && selectedEpisodeIndex >= 0
                                && selectedEpisodeIndex < prevActiveLine.episodes.size()
                                && matchesSelectedEpisodeLine(prevLineIdx, prevActiveLine))
                        ? prevActiveLine.episodes.get(selectedEpisodeIndex)
                        : null;
        PlaybackLineRules.showManageLineSheet(
                a,
                site,
                video,
                targetLineToManage,
                () ->
                        rebindDetailAfterLineManagement(
                                a,
                                site,
                                video,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels,
                                prevActiveLine,
                                prevActiveLineId,
                                prevActiveRawName,
                                prevLineIdx,
                                prevPage,
                                prevSelectedEp));
    }

    static void rebindDetailAfterLineManagement(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels,
            Cms.Line prevActiveLine,
            String prevActiveLineId,
            String prevActiveRawName,
            int prevFallbackLineIdx,
            int prevPage,
            Cms.Episode prevSelectedEp) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return;
        int reboundIdx =
                findLineIndexByStableIdentity(
                        video.lines,
                        prevActiveLine,
                        prevActiveLineId,
                        prevActiveRawName,
                        prevSelectedEp);
        int targetLineIdx;
        int targetPage;
        if (reboundIdx >= 0) {
            targetLineIdx = reboundIdx;
            Cms.Line reboundLine = video.lines.get(reboundIdx);
            if (userSelectedDetailTarget) {
                selectedEpisodeLine = reboundLine.name == null ? "" : reboundLine.name;
                selectedEpisodeLineId = reboundLine.lineId();
                selectedEpisodeLineIndex = reboundIdx;
                if (prevSelectedEp != null && reboundLine.episodes != null) {
                    int epPos = reboundLine.episodes.indexOf(prevSelectedEp);
                    if (epPos >= 0) {
                        selectedEpisodeIndex = epPos;
                    }
                }
            }
            targetPage =
                    EpisodeSelection.boundPage(
                            prevPage,
                            reboundLine.episodes != null ? reboundLine.episodes.size() : 0);
        } else {
            // The previously active line itself was hidden/removed: never transfer its selection
            // onto a remaining line, nor silently fall back to another line's history or Ep 1.
            // Keep the screen awaiting explicit user re-selection until they pick a line/episode.
            resetDetailSelectionState();
            awaitingExplicitReselection = true;
            if (a != null) a.resumeAt = 0;
            targetLineIdx = Math.max(0, Math.min(prevFallbackLineIdx, video.lines.size() - 1));
            Cms.Line fallbackLine = video.lines.get(targetLineIdx);
            targetPage =
                    EpisodeSelection.boundPage(
                            0,
                            fallbackLine != null && fallbackLine.episodes != null
                                    ? fallbackLine.episodes.size()
                                    : 0);
        }
        panel.removeAllViews();
        renderMobileEpisodes(
                a,
                site,
                video,
                targetLineIdx,
                targetPage,
                panel,
                remembered,
                discoveredSeasons,
                discoveredLabels);
    }

    static int resolveCurrentDetailLineIndex(MainActivity a, Cms.Video video, int fallbackLineIdx) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return 0;
        int n = video.lines.size();
        if (activeDetailLineIndex >= 0 && activeDetailLineIndex < n) {
            return activeDetailLineIndex;
        }
        if (a != null
                && a.current != null
                && a.current.selection != null
                && a.current.selection.selected
                && a.current.selection.line != null) {
            for (int i = 0; i < n; i++) {
                Cms.Line cand = video.lines.get(i);
                if (cand != null && Objects.equals(cand.name, a.current.selection.line)) {
                    return i;
                }
            }
        }
        return Math.max(0, Math.min(fallbackLineIdx, n - 1));
    }

    static int resolveCurrentDetailPageIndex(
            MainActivity a, Cms.Video video, int lineIndex, int fallbackPageIdx) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return 0;
        int safeLine = Math.max(0, Math.min(lineIndex, video.lines.size() - 1));
        Cms.Line line = video.lines.get(safeLine);
        int epCount = line != null && line.episodes != null ? line.episodes.size() : 0;
        int candidatePage = activeDetailLineIndex >= 0 ? activeDetailPage : fallbackPageIdx;
        if (activeDetailLineIndex < 0
                && a != null
                && a.current != null
                && a.current.selection != null
                && a.current.selection.selected) {
            candidatePage = a.current.selection.page;
        }
        return EpisodeSelection.boundPage(candidatePage, epCount);
    }

    private static final WeakHashMap<View, EpisodeSelectionState> SELECTION_STATES =
            new WeakHashMap<>();

    /** Pure-JVM policy: every newly opened video defaults cleanly to ascending (正序) order. */
    static boolean defaultEpisodeDescending() {
        return false;
    }

    /**
     * Pure-JVM policy: resolves initial highlighted &amp; scrolled episode index on open — locates
     * the last watched episode when watch history exists, otherwise defaults to Episode 1 (0).
     */
    static int resolveInitialEpisodeIndex(
            List<Cms.Episode> episodes, String rememberedEpisodeName) {
        if (episodes == null || episodes.isEmpty()) return 0;
        if (rememberedEpisodeName != null && !rememberedEpisodeName.isEmpty()) {
            for (int i = 0; i < episodes.size(); i++) {
                Cms.Episode ep = episodes.get(i);
                if (ep != null && rememberedEpisodeName.equals(ep.name)) {
                    return i;
                }
            }
        }
        return 0;
    }

    private static final class EpisodeCardHolder {
        final java.lang.ref.WeakReference<View> cardViewRef;
        final java.lang.ref.WeakReference<LinearLayout> ePillRef;
        final java.lang.ref.WeakReference<MobileIcons.IconView> playIconRef;
        final java.lang.ref.WeakReference<TextView> epTagTvRef;
        final java.lang.ref.WeakReference<View> activeRingRef;
        final java.lang.ref.WeakReference<TextView> subMetaTvRef;
        final java.lang.ref.WeakReference<TextView> headlineTvRef;
        final java.lang.ref.WeakReference<TextView> overviewTvRef;
        final int episodeNumber;
        final int displayPos;
        final boolean multiEpisode;
        final String rawEpName;
        final String yearPrefix;
        final String specBadge;
        final String fallbackHeadline;

        EpisodeCardHolder(
                View cardView,
                LinearLayout ePill,
                MobileIcons.IconView playIcon,
                TextView epTagTv,
                View activeRing,
                TextView subMetaTv,
                TextView headlineTv,
                TextView overviewTv,
                int episodeNumber,
                int displayPos,
                boolean multiEpisode,
                String rawEpName,
                String yearPrefix,
                String specBadge,
                String fallbackHeadline) {
            this.cardViewRef = new java.lang.ref.WeakReference<>(cardView);
            this.ePillRef = new java.lang.ref.WeakReference<>(ePill);
            this.playIconRef = new java.lang.ref.WeakReference<>(playIcon);
            this.epTagTvRef = new java.lang.ref.WeakReference<>(epTagTv);
            this.activeRingRef = new java.lang.ref.WeakReference<>(activeRing);
            this.subMetaTvRef = new java.lang.ref.WeakReference<>(subMetaTv);
            this.headlineTvRef = new java.lang.ref.WeakReference<>(headlineTv);
            this.overviewTvRef = new java.lang.ref.WeakReference<>(overviewTv);
            this.episodeNumber = episodeNumber;
            this.displayPos = displayPos;
            this.multiEpisode = multiEpisode;
            this.rawEpName = rawEpName == null ? "" : rawEpName;
            this.yearPrefix = yearPrefix == null ? "" : yearPrefix;
            this.specBadge = specBadge;
            this.fallbackHeadline = fallbackHeadline == null ? "" : fallbackHeadline;
        }

        void bindMetadata(
                MainActivity a,
                String workTitle,
                Map<Integer, TmdbService.EpisodeStill> episodes,
                org.json.JSONObject boundWork) {
            TextView subMetaTv = subMetaTvRef.get();
            TextView headlineTv = headlineTvRef.get();
            TextView overviewTv = overviewTvRef.get();
            TmdbService.EpisodeStill tmdbEp =
                    (episodeNumber > 0 && episodes != null) ? episodes.get(episodeNumber) : null;
            String subMeta =
                    formatEpisodeCardSubMeta(
                            yearPrefix, displayPos, episodeNumber, multiEpisode, specBadge, tmdbEp);
            if (subMetaTv != null && !subMeta.contentEquals(subMetaTv.getText())) {
                subMetaTv.setText(subMeta);
            }
            String headline =
                    resolveEpisodeDisplayTitle(
                            episodeNumber,
                            fallbackHeadline,
                            multiEpisode,
                            episodes,
                            boundWork,
                            workTitle,
                            rawEpName);
            if (headlineTv != null && !headline.contentEquals(headlineTv.getText())) {
                headlineTv.setText(headline);
            }
            if (overviewTv != null) {
                String overview =
                        resolveEpisodeDisplayOverview(
                                episodeNumber, episodes, boundWork, workTitle, rawEpName);
                if (!overview.isEmpty()) {
                    overviewTv.setText(overview);
                    overviewTv.setVisibility(View.VISIBLE);
                    final String sheetTitle =
                            multiEpisode
                                    ? ("第 "
                                            + (episodeNumber > 0 ? episodeNumber : displayPos)
                                            + " 集"
                                            + (!headline.isEmpty() && !headline.startsWith("第")
                                                    ? (" · " + headline)
                                                    : ""))
                                    : headline;
                    final String sheetSub = subMeta;
                    final String fullOverview = overview;
                    final java.lang.ref.WeakReference<View> playTriggerRef = cardViewRef;
                    overviewTv.setOnClickListener(
                            v -> {
                                android.content.Context ctx = v.getContext();
                                if (!(ctx instanceof MainActivity)) return;
                                showEpisodeSynopsisSheet(
                                        (MainActivity) ctx,
                                        sheetTitle,
                                        sheetSub,
                                        fullOverview,
                                        () -> {
                                            View cardV = playTriggerRef.get();
                                            if (cardV != null) cardV.performClick();
                                        });
                            });
                } else {
                    overviewTv.setText("");
                    overviewTv.setVisibility(View.GONE);
                    overviewTv.setOnClickListener(null);
                }
            }
        }
    }

    private static final class EpisodeSelectionState {
        final String lineName;
        final String lineId;
        final int lineIndex;
        final int page;
        final boolean descending;
        final Cms.Site site;
        final Cms.Video video;
        final java.lang.ref.WeakReference<LinearLayout> panelRef;
        final WatchHistory.Entry remembered;
        final java.util.Map<Integer, Cms.Video> discoveredSeasons;
        final java.util.Map<Integer, String> discoveredLabels;
        final boolean aiUnlocked;
        final int storedCleanMode;
        final Map<Integer, java.lang.ref.WeakReference<TextView>> numPills = new HashMap<>();
        final Map<Integer, EpisodeCardHolder> cards = new HashMap<>();
        java.lang.ref.WeakReference<HorizontalScrollView> numScrollRef;
        java.lang.ref.WeakReference<HorizontalScrollView> cardScrollRef;

        EpisodeSelectionState(
                String lineName,
                String lineId,
                int lineIndex,
                int page,
                boolean descending,
                Cms.Site site,
                Cms.Video video,
                LinearLayout panel,
                WatchHistory.Entry remembered,
                java.util.Map<Integer, Cms.Video> discoveredSeasons,
                java.util.Map<Integer, String> discoveredLabels,
                boolean aiUnlocked,
                int storedCleanMode) {
            this.lineName = lineName == null ? "" : lineName;
            this.lineId = lineId == null ? "" : lineId;
            this.lineIndex = lineIndex;
            this.page = page;
            this.descending = descending;
            this.site = site;
            this.video = video;
            this.panelRef = panel == null ? null : new java.lang.ref.WeakReference<>(panel);
            this.remembered = remembered;
            this.discoveredSeasons = discoveredSeasons;
            this.discoveredLabels = discoveredLabels;
            this.aiUnlocked = aiUnlocked;
            this.storedCleanMode = storedCleanMode;
        }

        boolean matchesLine(String targetLineId, String targetLineName) {
            if (targetLineId != null && !targetLineId.isEmpty() && !lineId.isEmpty()) {
                return targetLineId.equals(lineId);
            }
            return targetLineName != null && targetLineName.equals(lineName);
        }

        boolean containsEpisode(int epIdx) {
            return numPills.containsKey(epIdx) || cards.containsKey(epIdx);
        }

        void setNumScroll(HorizontalScrollView sv) {
            this.numScrollRef = sv == null ? null : new java.lang.ref.WeakReference<>(sv);
        }

        void setCardScroll(HorizontalScrollView sv) {
            this.cardScrollRef = sv == null ? null : new java.lang.ref.WeakReference<>(sv);
        }

        void putNumPill(int idx, TextView pill) {
            if (pill != null) {
                numPills.put(idx, new java.lang.ref.WeakReference<>(pill));
            }
        }

        void scrollToEpisode(final int epIdx, final boolean smooth) {
            final HorizontalScrollView numScroll = numScrollRef == null ? null : numScrollRef.get();
            if (numScroll != null) {
                java.lang.ref.WeakReference<TextView> pillRef = numPills.get(epIdx);
                final View pill = pillRef == null ? null : pillRef.get();
                if (pill != null) {
                    numScroll.post(
                            () -> {
                                int targetX =
                                        Math.max(
                                                0,
                                                pill.getLeft()
                                                        - (numScroll.getWidth() - pill.getWidth())
                                                                / 2);
                                if (smooth) numScroll.smoothScrollTo(targetX, 0);
                                else numScroll.scrollTo(targetX, 0);
                            });
                }
            }
            final HorizontalScrollView cardScroll =
                    cardScrollRef == null ? null : cardScrollRef.get();
            if (cardScroll != null) {
                final EpisodeCardHolder holder = cards.get(epIdx);
                final View cardV = holder == null ? null : holder.cardViewRef.get();
                if (cardV != null) {
                    cardScroll.post(
                            () -> {
                                int xInRow = 0;
                                View cur = cardV;
                                while (cur != null
                                        && cur.getParent() != cardScroll
                                        && cur.getParent() instanceof View) {
                                    xInRow += cur.getLeft();
                                    cur = (View) cur.getParent();
                                }
                                int targetX = Math.max(0, xInRow);
                                if (smooth) cardScroll.smoothScrollTo(targetX, 0);
                                else cardScroll.scrollTo(targetX, 0);
                            });
                }
            }
        }

        void applySelection(MainActivity a, int activeIdx) {
            MobileTheme.Palette p = MobileTheme.of(a);
            for (Map.Entry<Integer, java.lang.ref.WeakReference<TextView>> entry :
                    numPills.entrySet()) {
                boolean sel = entry.getKey() == activeIdx;
                TextView pill = entry.getValue() == null ? null : entry.getValue().get();
                if (pill == null) continue;
                pill.setTextColor(sel ? p.accentOnFill : DETAIL_INK_PRIMARY);
                pill.setBackground(
                        MobileTheme.insetControl(
                                a,
                                sel
                                        ? MobileTheme.accentPillBg(a, 12f)
                                        : detailPosterChipBg(a, false, 12f),
                                3,
                                4));
                pill.setPadding(a.dp(8), 0, a.dp(8), 0);
                if (sel) {
                    MobileMotion.popBounce(pill);
                }
            }
            for (Map.Entry<Integer, EpisodeCardHolder> entry : cards.entrySet()) {
                boolean sel = entry.getKey() == activeIdx;
                EpisodeCardHolder h = entry.getValue();
                if (h == null) continue;
                LinearLayout ePill = h.ePillRef.get();
                MobileIcons.IconView playIcon = h.playIconRef.get();
                TextView epTagTv = h.epTagTvRef.get();
                View activeRing = h.activeRingRef.get();
                TextView headlineTv = h.headlineTvRef.get();
                if (ePill != null) {
                    ePill.setBackground(sel ? MobileTheme.accentPillBg(a, 6) : a.bg(0xB00A0B0E, 6));
                }
                if (playIcon != null) playIcon.setTint(sel ? p.accentOnFill : Color.WHITE);
                if (epTagTv != null) epTagTv.setTextColor(sel ? p.accentOnFill : Color.WHITE);
                if (activeRing != null) activeRing.setVisibility(sel ? View.VISIBLE : View.GONE);
                if (headlineTv != null) {
                    headlineTv.setTextColor(sel ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
                }
            }
        }
    }

    static int resolveEpisodeIndexInLine(Cms.Line line, Cms.Episode ep) {
        if (line == null || ep == null || line.episodes == null || line.episodes.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < line.episodes.size(); i++) {
            if (line.episodes.get(i) == ep) return i;
        }
        String targetUrl = ep.url == null ? "" : ep.url.trim();
        String targetName = ep.name == null ? "" : ep.name.trim();
        if (!targetUrl.isEmpty()) {
            for (int i = 0; i < line.episodes.size(); i++) {
                Cms.Episode cand = line.episodes.get(i);
                if (cand == null) continue;
                String candUrl = cand.url == null ? "" : cand.url.trim();
                String candName = cand.name == null ? "" : cand.name.trim();
                if (targetUrl.equals(candUrl) && targetName.equals(candName)) {
                    return i;
                }
            }
            for (int i = 0; i < line.episodes.size(); i++) {
                Cms.Episode cand = line.episodes.get(i);
                if (cand == null) continue;
                String candUrl = cand.url == null ? "" : cand.url.trim();
                if (targetUrl.equals(candUrl)) {
                    return i;
                }
            }
        }
        if (!targetName.isEmpty()) {
            for (int i = 0; i < line.episodes.size(); i++) {
                Cms.Episode cand = line.episodes.get(i);
                if (cand == null) continue;
                String candUrl = cand.url == null ? "" : cand.url.trim();
                // Never fall back to name-only matching when both episodes carry distinct URLs
                // (prevents cross-video matching on generic names like "第2集").
                if (!targetUrl.isEmpty() && !candUrl.isEmpty()) continue;
                if (targetName.equals(cand.name == null ? "" : cand.name.trim())) {
                    return i;
                }
            }
        }
        return -1;
    }

    static int findLineIndexInVideo(Cms.Video video, Cms.Line line, Cms.Episode ep) {
        if (video == null || video.lines == null || line == null) return -1;
        for (int i = 0; i < video.lines.size(); i++) {
            if (video.lines.get(i) == line) return i;
        }
        if (ep == null) return -1;
        String targetLineId = line.lineId();
        String targetUrl = ep.url == null ? "" : ep.url.trim();
        if (targetLineId != null && !targetLineId.isEmpty()) {
            for (int i = 0; i < video.lines.size(); i++) {
                Cms.Line cand = video.lines.get(i);
                if (cand == null || !targetLineId.equals(cand.lineId())) continue;
                if (cand.episodes == null) continue;
                for (int j = 0; j < cand.episodes.size(); j++) {
                    Cms.Episode candEp = cand.episodes.get(j);
                    if (candEp == null) continue;
                    if (candEp == ep) return i;
                    String candUrl = candEp.url == null ? "" : candEp.url.trim();
                    if (!targetUrl.isEmpty() && targetUrl.equals(candUrl)) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    /**
     * Synchronizes the detail screen's episode strip highlight, page, line strip, scroll position,
     * primary play button action/label, and download button whenever playback switches or
     * auto-advances to another episode (#301).
     */
    static void syncActiveEpisodeHighlight(MainActivity a, Cms.Line line, Cms.Episode ep) {
        if (line == null || ep == null) return;
        final int epIdx = resolveEpisodeIndexInLine(line, ep);
        if (epIdx < 0) return;
        final String lineName = line.name == null ? "" : line.name;
        final String lineId = line.lineId();
        if (a == null) {
            awaitingExplicitReselection = false;
            userSelectedDetailTarget = true;
            selectedEpisodeLine = lineName;
            selectedEpisodeLineId = lineId;
            selectedEpisodeIndex = epIdx;
            return;
        }
        if (a.isFinishing()) return;
        Runnable applyUi =
                () -> {
                    if (a.isFinishing() || a.isDestroyed()) return;
                    View bodyHost =
                            a.root == null ? null : a.root.findViewWithTag("detail-episodes-body");
                    EpisodeSelectionState state =
                            bodyHost == null ? null : SELECTION_STATES.get(bodyHost);
                    if (state != null && state.video != null) {
                        int lineIdx = findLineIndexInVideo(state.video, line, ep);
                        if (lineIdx < 0) {
                            // Another video's detail page is currently visible (e.g. background
                            // floating mini player auto-advanced); do not hijack its state.
                            return;
                        }
                        Cms.Line targetLine = state.video.lines.get(lineIdx);
                        int targetEpIdx = resolveEpisodeIndexInLine(targetLine, ep);
                        if (targetEpIdx < 0) targetEpIdx = epIdx;
                        Cms.Episode targetEp =
                                targetEpIdx >= 0 && targetEpIdx < targetLine.episodes.size()
                                        ? targetLine.episodes.get(targetEpIdx)
                                        : ep;
                        awaitingExplicitReselection = false;
                        userSelectedDetailTarget = true;
                        selectedEpisodeLine = targetLine.name == null ? "" : targetLine.name;
                        selectedEpisodeLineId = targetLine.lineId();
                        selectedEpisodeLineIndex = lineIdx;
                        selectedEpisodeIndex = targetEpIdx;
                        activeDetailLineIndex = lineIdx;

                        int total = targetLine.episodes.size();
                        int visIdx =
                                activeVideoDescending ? (total - 1 - targetEpIdx) : targetEpIdx;
                        int targetPage = total > 0 ? Math.max(0, visIdx / 50) : 0;
                        activeDetailPage = targetPage;

                        boolean sameRenderedLine =
                                state.lineIndex == lineIdx
                                        && state.matchesLine(
                                                selectedEpisodeLineId, selectedEpisodeLine);
                        if (sameRenderedLine && state.containsEpisode(targetEpIdx)) {
                            state.applySelection(a, targetEpIdx);
                            state.scrollToEpisode(targetEpIdx, true);
                            View playBtnView = a.root.findViewWithTag("detail-play");
                            if (playBtnView instanceof Button) {
                                PrimaryPlayAction pickedAction =
                                        resolvePrimaryPlayAction(
                                                state.video,
                                                lineIdx,
                                                state.remembered,
                                                true,
                                                targetLine,
                                                targetEpIdx,
                                                state.aiUnlocked,
                                                state.storedCleanMode);
                                bindPrimaryPlayButton(
                                        a,
                                        state.site,
                                        state.video,
                                        (Button) playBtnView,
                                        pickedAction);
                            }
                            bindTopDownloadButton(
                                    a,
                                    state.site,
                                    state.video,
                                    targetLine,
                                    targetEp,
                                    targetEpIdx,
                                    true);
                        } else {
                            LinearLayout panel =
                                    state.panelRef == null ? null : state.panelRef.get();
                            if (panel != null && UiCompat.isAttached(panel)) {
                                renderMobileEpisodes(
                                        a,
                                        state.site,
                                        state.video,
                                        lineIdx,
                                        targetPage,
                                        panel,
                                        state.remembered,
                                        state.discoveredSeasons,
                                        state.discoveredLabels);
                                View nextBody = a.root.findViewWithTag("detail-episodes-body");
                                EpisodeSelectionState nextState =
                                        nextBody == null ? null : SELECTION_STATES.get(nextBody);
                                if (nextState != null) {
                                    nextState.scrollToEpisode(targetEpIdx, true);
                                }
                            }
                        }
                        return;
                    }
                    awaitingExplicitReselection = false;
                    userSelectedDetailTarget = true;
                    selectedEpisodeLine = lineName;
                    selectedEpisodeLineId = lineId;
                    selectedEpisodeIndex = epIdx;
                };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            applyUi.run();
        } else {
            a.ui.post(applyUi);
        }
    }

    private static void refreshSelectedEpisodeHighlight(
            MainActivity a, String lineId, String lineName, int activeIdx) {
        refreshSelectedEpisodeHighlight(a, lineId, lineName, activeIdx, false);
    }

    private static void refreshSelectedEpisodeHighlight(
            MainActivity a, String lineId, String lineName, int activeIdx, boolean scrollIntoView) {
        if (a == null || a.root == null) return;
        View bodyHost = a.root.findViewWithTag("detail-episodes-body");
        if (bodyHost == null) return;
        EpisodeSelectionState state = SELECTION_STATES.get(bodyHost);
        if (state != null && state.matchesLine(lineId, lineName)) {
            state.applySelection(a, activeIdx);
            if (scrollIntoView) {
                state.scrollToEpisode(activeIdx, true);
            }
        }
    }

    /**
     * Pure-JVM progressive-disclosure policy: hide sort & all-episodes grid on 1-episode titles.
     */
    static boolean shouldShowMultiEpisodeTools(int episodeCount) {
        return episodeCount > 1;
    }

    // HarmonyOS Detail & Mini-Player Multi-Style Episode Layout Tokens
    static final int EP_STYLE_STILL = 0;
    static final int EP_STYLE_COMPACT = 1;
    static final int EP_STYLE_LIST = 2;
    static final int EP_FLOW_HORIZONTAL = 0;
    static final int EP_FLOW_VERTICAL = 1;
    private static boolean episodeLayoutPanelOpen = false;
    private static boolean episodesSectionCollapsed = false;
    private static Runnable sActiveScrapeRefreshCallback = null;
    private static final List<TmdbService.CastCredit> activeTmdbCastCredits = new ArrayList<>();

    static int clampEpisodeStyle(int raw) {
        return raw >= EP_STYLE_STILL && raw <= EP_STYLE_LIST ? raw : EP_STYLE_STILL;
    }

    static String episodeStyleLabel(int style) {
        switch (clampEpisodeStyle(style)) {
            case EP_STYLE_COMPACT:
                return "精致小卡";
            case EP_STYLE_LIST:
                return "图文详列";
            case EP_STYLE_STILL:
            default:
                return "剧照大卡";
        }
    }

    static int clampEpisodeColumns(int raw) {
        return Math.max(0, Math.min(6, raw));
    }

    static int clampEpisodeFlow(int raw) {
        return raw == EP_FLOW_VERTICAL ? EP_FLOW_VERTICAL : EP_FLOW_HORIZONTAL;
    }

    static int clampEpisodeRows(int raw) {
        return Math.max(1, Math.min(4, raw));
    }

    /**
     * Pure-JVM responsive column count resolver aligned with HarmonyOS {@code Index.ets} episode
     * matrix ({@code detailEpisodeStyle / detailEpisodeColumns}).
     */
    static int resolveEpisodeColumns(int prefCols, int style, float contentWidthDp) {
        int clampedPref = clampEpisodeColumns(prefCols);
        if (clampedPref > 0) return clampedPref;
        float w = Float.isFinite(contentWidthDp) && contentWidthDp > 0f ? contentWidthDp : 380f;
        switch (clampEpisodeStyle(style)) {
            case EP_STYLE_COMPACT:
                if (w >= 720f) return 6;
                if (w >= 480f) return 5;
                return 4;
            case EP_STYLE_LIST:
                return w >= 660f ? 2 : 1;
            case EP_STYLE_STILL:
            default:
                if (w >= 760f) return 3;
                if (w >= 460f) return 2;
                return 2;
        }
    }

    /** Pure-JVM HarmonyOS scroll-driven backdrop veil & blur progress ({@code [0, 1]}). */
    static float computeBackdropScrollVeil(int scrollYPx, int maxRangePx) {
        if (scrollYPx <= 0 || maxRangePx <= 0) return 0f;
        float raw = scrollYPx / (float) maxRangePx;
        return Math.max(0f, Math.min(1f, raw));
    }

    /** Pure-JVM actor list parser for HarmonyOS circular cast avatar strip. */
    static List<String> parseCastNames(String rawActors) {
        List<String> out = new ArrayList<>();
        if (rawActors == null || rawActors.trim().isEmpty()) return out;
        String cleaned = rawActors.replace("演职员：", "").replace("主演：", "").replace("演员：", "").trim();
        String[] parts = cleaned.split("[,/，、;；|\\n]+");
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (String p : parts) {
            String name = p == null ? "" : p.trim();
            if (name.length() < 1 || name.length() > 26 || isPlaceholderMeta(name)) continue;
            if (seen.add(name)) {
                out.add(name);
                if (out.size() >= 12) break;
            }
        }
        return out;
    }

    static final String RESELECT_BUTTON_TEXT = "原线路已变更 · 请重选";
    static final String RESELECT_TOAST_TEXT = "上次的线路或集数已变更，请在下方重新选择线路或剧集";

    /**
     * Resolved primary play button state on {@link MobileDetailScreen}. When watch history exists
     * for the current title on the same site, {@link HistoryResumeMatcher#matchEpisode} returns
     * {@code null} (e.g. original Quark drive vanished and only Baidu remains), and the user has
     * not explicitly chosen a replacement line/episode yet, {@code requiresReselection} is {@code
     * true} so the primary button prompts re-selection instead of silently playing a default
     * episode on another drive.
     */
    static final class PrimaryPlayAction {
        final boolean requiresReselection;
        final String buttonLabel;
        final Cms.Line line;
        final Cms.Episode episode;
        final int episodeIndex;
        final int resumePositionMs;

        PrimaryPlayAction(
                boolean requiresReselection,
                String buttonLabel,
                Cms.Line line,
                Cms.Episode episode,
                int episodeIndex,
                int resumePositionMs) {
            this.requiresReselection = requiresReselection;
            this.buttonLabel = buttonLabel;
            this.line = line;
            this.episode = episode;
            this.episodeIndex = episodeIndex;
            this.resumePositionMs = resumePositionMs;
        }
    }

    static PrimaryPlayAction resolvePrimaryPlayAction(
            Cms.Video video,
            int preferredLineIndex,
            WatchHistory.Entry remembered,
            boolean userSelected,
            Cms.Line userSelectedLine,
            int userSelectedEpIndex,
            boolean aiUnlocked,
            int storedCleanMode) {
        return resolvePrimaryPlayAction(
                video,
                preferredLineIndex,
                remembered,
                userSelected,
                userSelectedLine,
                userSelectedEpIndex,
                false,
                aiUnlocked,
                storedCleanMode);
    }

    static PrimaryPlayAction resolvePrimaryPlayAction(
            Cms.Video video,
            int preferredLineIndex,
            WatchHistory.Entry remembered,
            boolean userSelected,
            Cms.Line userSelectedLine,
            int userSelectedEpIndex,
            boolean awaitingReselection,
            boolean aiUnlocked,
            int storedCleanMode) {
        if (video == null || video.lines == null || video.lines.isEmpty()) {
            return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
        }
        if (userSelected
                && userSelectedLine != null
                && userSelectedLine.episodes != null
                && !userSelectedLine.episodes.isEmpty()) {
            int epIdx =
                    Math.max(
                            0, Math.min(userSelectedEpIndex, userSelectedLine.episodes.size() - 1));
            Cms.Episode ep = userSelectedLine.episodes.get(epIdx);
            int resumePos =
                    remembered != null
                            ? HistoryResumeMatcher.resolveResumePositionMs(
                                    userSelectedLine, ep, epIdx, remembered)
                            : 0;
            String label =
                    formatPlayEpisodeLabel(
                            ep == null ? "" : ep.name, epIdx + 1, aiUnlocked, storedCleanMode);
            return new PrimaryPlayAction(false, label, userSelectedLine, ep, epIdx, resumePos);
        }
        if (awaitingReselection) {
            return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
        }
        if (remembered != null) {
            HistoryResumeMatcher.EpisodeMatch matched =
                    HistoryResumeMatcher.matchEpisode(video, remembered);
            if (matched == null || matched.line == null || matched.episode == null) {
                return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
            }
            int epIdx =
                    matched.line.episodes != null
                            ? matched.line.episodes.indexOf(matched.episode)
                            : -1;
            int safeIdx = Math.max(0, epIdx);
            int resumePos =
                    HistoryResumeMatcher.resolveResumePositionMs(
                            matched.line, matched.episode, epIdx, remembered);
            String label =
                    formatPlayEpisodeLabel(
                            matched.episode.name, safeIdx + 1, aiUnlocked, storedCleanMode);
            return new PrimaryPlayAction(
                    false, label, matched.line, matched.episode, safeIdx, resumePos);
        }
        int safeLineIdx = Math.max(0, Math.min(preferredLineIndex, video.lines.size() - 1));
        Cms.Line defLine = video.lines.get(safeLineIdx);
        if (defLine == null || defLine.episodes == null || defLine.episodes.isEmpty()) {
            return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
        }
        Cms.Episode defEp = defLine.episodes.get(0);
        String label =
                formatPlayEpisodeLabel(
                        defEp == null ? "" : defEp.name, 1, aiUnlocked, storedCleanMode);
        return new PrimaryPlayAction(false, label, defLine, defEp, 0, 0);
    }

    static PrimaryPlayAction resolveCrossSourcePlayAction(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int preferredLineIndex,
            WatchHistory.Entry remembered,
            boolean userSelected,
            Cms.Line userSelectedLine,
            int userSelectedEpIndex,
            boolean awaitingReselection,
            boolean aiUnlocked,
            int storedCleanMode) {
        if (video == null || video.lines == null || video.lines.isEmpty()) {
            return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
        }
        if (userSelected
                && userSelectedLine != null
                && userSelectedLine.episodes != null
                && !userSelectedLine.episodes.isEmpty()) {
            HistoryResumeMatcher.EpisodeMatch lineMatch =
                    remembered != null
                            ? HistoryResumeMatcher.matchEpisodeOnSpecificLine(
                                    video, userSelectedLine, remembered, true)
                            : null;
            if (userSelectedEpIndex >= 0) {
                int epIdx = Math.min(userSelectedEpIndex, userSelectedLine.episodes.size() - 1);
                Cms.Episode ep = userSelectedLine.episodes.get(epIdx);
                int resumePos =
                        (lineMatch != null && lineMatch.episode == ep && remembered != null)
                                ? HistoryResumeMatcher.resolveFailoverResumePositionMs(
                                        lineMatch, remembered)
                                : 0;
                String label =
                        formatPlayEpisodeLabel(
                                ep == null ? "" : ep.name, epIdx + 1, aiUnlocked, storedCleanMode);
                return new PrimaryPlayAction(false, label, userSelectedLine, ep, epIdx, resumePos);
            }
            if (lineMatch != null && lineMatch.episode != null) {
                int epIdx = Math.max(0, userSelectedLine.episodes.indexOf(lineMatch.episode));
                int resumePos =
                        HistoryResumeMatcher.resolveFailoverResumePositionMs(lineMatch, remembered);
                String label =
                        formatPlayEpisodeLabel(
                                lineMatch.episode.name, epIdx + 1, aiUnlocked, storedCleanMode);
                return new PrimaryPlayAction(
                        false, label, userSelectedLine, lineMatch.episode, epIdx, resumePos);
            }
            Cms.Episode firstEp = userSelectedLine.episodes.get(0);
            String label =
                    formatPlayEpisodeLabel(
                            firstEp == null ? "" : firstEp.name, 1, aiUnlocked, storedCleanMode);
            return new PrimaryPlayAction(false, label, userSelectedLine, firstEp, 0, 0);
        }
        if (awaitingReselection) {
            return new PrimaryPlayAction(true, RESELECT_BUTTON_TEXT, null, null, -1, 0);
        }
        if (remembered != null) {
            Cms.Video playableOnly =
                    MobileDetailRoutePicker.filterPlayableLinesView(a, site, video);
            Cms.Video targetPool =
                    (playableOnly != null && !playableOnly.lines.isEmpty()) ? playableOnly : video;
            HistoryResumeMatcher.EpisodeMatch failoverMatch =
                    HistoryResumeMatcher.matchEpisodeForFailover(targetPool, remembered);
            if (failoverMatch != null
                    && failoverMatch.line != null
                    && failoverMatch.episode != null) {
                int epIdx =
                        failoverMatch.line.episodes != null
                                ? Math.max(
                                        0,
                                        failoverMatch.line.episodes.indexOf(failoverMatch.episode))
                                : 0;
                int resumePos =
                        HistoryResumeMatcher.resolveFailoverResumePositionMs(
                                failoverMatch, remembered);
                String label =
                        formatPlayEpisodeLabel(
                                failoverMatch.episode.name, epIdx + 1, aiUnlocked, storedCleanMode);
                return new PrimaryPlayAction(
                        false, label, failoverMatch.line, failoverMatch.episode, epIdx, resumePos);
            }
        }
        return resolvePrimaryPlayAction(
                video,
                preferredLineIndex,
                null,
                false,
                null,
                -1,
                false,
                aiUnlocked,
                storedCleanMode);
    }

    private static CharSequence buildPlayButtonLabel(
            MainActivity a, int iconColor, String episodeLabel) {
        SpannableStringBuilder ssb = new SpannableStringBuilder("  播放 · " + episodeLabel);
        MobileIcons.IconDrawable playIcon =
                MobileIcons.drawable(a, MobileIcons.IC_PLAY, 14f, iconColor);
        ssb.setSpan(
                new ImageSpan(playIcon, ImageSpan.ALIGN_BASELINE),
                0,
                1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return ssb;
    }

    private static CharSequence buildReselectButtonLabel(
            MainActivity a, int iconColor, String label) {
        SpannableStringBuilder ssb = new SpannableStringBuilder("  " + label);
        MobileIcons.IconDrawable switchIcon =
                MobileIcons.drawable(a, MobileIcons.IC_SWITCH_SOURCE, 14f, iconColor);
        ssb.setSpan(
                new ImageSpan(switchIcon, ImageSpan.ALIGN_BASELINE),
                0,
                1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        return ssb;
    }

    private static void promptReselectLineOrEpisode(MainActivity a) {
        if (a == null) return;
        a.resumeAt = 0;
        a.toast(RESELECT_TOAST_TEXT);
        if (a.scroll instanceof ScrollView && a.root != null) {
            View epPanel = a.root.findViewWithTag("detail-episodes");
            if (epPanel != null && epPanel.getTop() > 0) {
                ((ScrollView) a.scroll).smoothScrollTo(0, epPanel.getTop());
            }
        }
    }

    private static void bindTopDownloadButton(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line line,
            Cms.Episode targetEpisode,
            int targetEpisodeIndex,
            boolean preselectDefault) {
        if (a == null || a.root == null || line == null) return;
        View topDownView = a.root.findViewWithTag("episodes-download");
        if (topDownView == null) return;
        final String safeName =
                targetEpisode != null && targetEpisode.name != null ? targetEpisode.name : "";
        topDownView.setOnClickListener(
                v ->
                        MobileDownloads.pick(
                                a,
                                site,
                                video,
                                line,
                                targetEpisode,
                                targetEpisodeIndex,
                                safeName,
                                preselectDefault));
    }

    private static void bindPrimaryPlayButton(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Button playBtn,
            PrimaryPlayAction action) {
        bindPrimaryPlayButton(a, site, video, playBtn, action, false);
    }

    private static void bindPrimaryPlayButton(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Button playBtn,
            PrimaryPlayAction action,
            boolean fromCrossSource) {
        MobileTheme.Palette p = MobileTheme.of(a);
        if (action == null
                || action.requiresReselection
                || action.line == null
                || action.episode == null) {
            if (a != null) a.resumeAt = 0;
            String label =
                    action != null && action.buttonLabel != null && !action.buttonLabel.isEmpty()
                            ? action.buttonLabel
                            : RESELECT_BUTTON_TEXT;
            playBtn.setText(buildReselectButtonLabel(a, p.accentOnFill, label));
            playBtn.setOnClickListener(view -> promptReselectLineOrEpisode(a));
            return;
        }
        playBtn.setText(buildPlayButtonLabel(a, p.accentOnFill, action.buttonLabel));
        playBtn.setOnClickListener(
                view -> {
                    a.resumeAt = action.resumePositionMs;
                    if (fromCrossSource && action.resumePositionMs >= 5000) {
                        a.toast(
                                "已同步跨源进度 · 从 "
                                        + PlaybackController.formatTime(action.resumePositionMs)
                                        + " 继续");
                    }
                    handleDetailEpisodeTap(
                            a,
                            site,
                            video,
                            action.line,
                            action.episode,
                            action.episodeIndex + 1,
                            true);
                });
    }

    static void pauseBackgroundRouteWavesForPlayback() {
        MobileDetailRoutePicker.DetailRouteSession rs = activeRouteSession;
        if (rs != null) {
            rs.pauseBackgroundWavesForPlayback();
        }
    }

    private static void handleDetailEpisodeTap(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line line,
            Cms.Episode ep,
            int epNumber,
            boolean forcePlay) {
        pauseBackgroundRouteWavesForPlayback();
        int tapMode =
                MobilePlaybackPolicy.detailTapMode(
                        a.mobilePrefs().getInt(Prefs.DETAIL_TAP_MODE, 0),
                        a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer));
        if (!forcePlay && tapMode == 2) {
            awaitingExplicitReselection = false;
            userSelectedDetailTarget = true;
            selectedEpisodeLine = line.name == null ? "" : line.name;
            selectedEpisodeLineId = line.lineId();
            selectedEpisodeLineIndex =
                    video != null && video.lines != null ? video.lines.indexOf(line) : -1;
            selectedEpisodeIndex = Math.max(0, epNumber - 1);
            if (selectedEpisodeLineIndex >= 0) {
                activeDetailLineIndex = selectedEpisodeLineIndex;
            }
            refreshSelectedEpisodeHighlight(
                    a, selectedEpisodeLineId, selectedEpisodeLine, selectedEpisodeIndex);
            View playBtnView = a.root == null ? null : a.root.findViewWithTag("detail-play");
            if (playBtnView instanceof Button) {
                Button playBtn = (Button) playBtnView;
                MobileTheme.Palette p = MobileTheme.of(a);
                String playLbl = formatPlayEpisodeLabel(ep.name, epNumber);
                final int savedResume = a.resumeAt;
                playBtn.setText(buildPlayButtonLabel(a, p.accentOnFill, playLbl));
                playBtn.setOnClickListener(
                        v -> {
                            a.resumeAt = savedResume;
                            handleDetailEpisodeTap(a, site, video, line, ep, epNumber, true);
                        });
                MobileMotion.popBounce(playBtn);
            }
            a.toast("已选中：" + ep.name + "（点击上方主播放钮开始播放）");
            return;
        }
        if (tapMode == 0 && a.root != null) {
            MobileInlinePlayer inline = obtainInlinePlayer(a);
            if (inline != null) {
                SeasonMeta sm = parseSeasonMeta(video.title);
                boolean directLocalFixture =
                        site != null
                                && "qa_fixture".equals(site.key)
                                && ep != null
                                && ep.url != null
                                && ep.url.startsWith("file://");
                if (directLocalFixture) {
                    inline.startEpisode(
                            site,
                            video,
                            line,
                            ep,
                            activeTmdbId,
                            activeTmdbIsTv,
                            sm.seasonNumber,
                            epNumber,
                            ep,
                            false);
                } else {
                    inline.startEpisode(
                            site,
                            video,
                            line,
                            ep,
                            activeTmdbId,
                            activeTmdbIsTv,
                            sm.seasonNumber,
                            epNumber);
                }
                return;
            }
        }
        a.resolvePlayer(site, video, line, ep);
    }

    /**
     * Zero-rebuild fast return from Fullscreen VOD Player back into the retained {@link
     * DetailPostureHost}: re-attaches the already-built Detail view hierarchy in 0ms instead of
     * re-inflating 500+ views and re-running multi-source route queries from scratch.
     */
    static boolean tryResumeRetainedDetailForInlineReturn(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line activeLine,
            Cms.Episode activeEp) {
        if (a == null || a.isFinishing() || site == null || video == null) return false;
        DetailPostureHost host = sActiveHost.get();
        if (host == null || host.a != a || host.root == null) return false;
        Cms.Site hostSite =
                host.activeSiteRef != null && host.activeSiteRef.length > 0
                        ? host.activeSiteRef[0]
                        : null;
        Cms.Video hostVideo =
                host.activeVideoRef != null && host.activeVideoRef.length > 0
                        ? host.activeVideoRef[0]
                        : null;
        if (hostSite == null
                || hostVideo == null
                || !java.util.Objects.equals(hostSite.key, site.key)
                || !java.util.Objects.equals(hostVideo.id, video.id)) {
            return false;
        }
        if (MobileTheme.isDark(a) != (MobileTheme.of(a).isDark)) {
            return false;
        }
        if (host.root.getParent() instanceof ViewGroup) {
            View content = a.findViewById(android.R.id.content);
            if (host.root.getParent() != content) {
                ((ViewGroup) host.root.getParent()).removeView(host.root);
            }
        }
        host.generation = a.generation;
        if (activeRouteSession != null && activeRouteSession.canReviveForHost(a)) {
            activeRouteSession.rebindToHostGeneration(a.generation);
            final MobileDetailRoutePicker.DetailRouteSession resumedSession = activeRouteSession;
            synchronized (a.pageRequests) {
                a.pageRequests.add(
                        new java.util.concurrent.FutureTask<Void>(() -> {}, null) {
                            @Override
                            public boolean cancel(boolean mayInterruptIfRunning) {
                                if (a.fullscreenInlineReturn != null
                                        || (a.current != null && a.current.player)) {
                                    resumedSession.pauseBackgroundWavesForPlayback();
                                } else {
                                    resumedSession.cancelAll();
                                }
                                return super.cancel(mayInterruptIfRunning);
                            }
                        });
            }
        }
        a.root = host.root;
        a.setContentView(host.root);
        a.watchRootLayout(host.root);
        a.scroll = host.activeScrollView != null ? host.activeScrollView : host.scrollView;
        markMobileDetailScreen(a);
        if (activeLine != null && activeEp != null) {
            syncActiveEpisodeHighlight(a, activeLine, activeEp);
        }
        // Pre-mark inline playback active before posture layout so returning from fullscreen or
        // short-drama mode mounts the opaque companion deck in one pass without poster bleed.
        host.lastPlayingInline = true;
        host.relayoutInProgress = true;
        try {
            host.inlineSlot.setVisibility(View.VISIBLE);
        } finally {
            host.relayoutInProgress = false;
        }
        host.applyPostureLayout(computeDetailPostureSpec(a));
        ImageLoader.resumeMissingPosters(a, host.root);
        return true;
    }

    static MobileInlinePlayer obtainInlinePlayer(MainActivity a) {
        if (a == null || a.root == null) return null;
        View slotView = a.root.findViewWithTag("detail-inline-slot");
        DetailPostureHost host = sActiveHost.get();
        if (!(slotView instanceof FrameLayout)
                && host != null
                && host.a == a
                && host.generation == a.generation) {
            slotView = host.inlineSlot;
        }
        if (!(slotView instanceof FrameLayout)) return null;
        final FrameLayout slot = (FrameLayout) slotView;
        View nav = a.root.findViewWithTag("detail-top-nav");
        if (nav == null && host != null && host.a == a) nav = host.topNavRow;
        final View finalNav = nav;
        if (finalNav != null) finalNav.setVisibility(View.GONE);
        if (a.inlinePlayer != null && isInlinePlayerClosed(a.inlinePlayer)) {
            a.inlinePlayer = null;
        }
        if (a.inlinePlayer == null) {
            a.inlinePlayer =
                    new MobileInlinePlayer(
                            a,
                            slot,
                            () -> {
                                if (finalNav != null) finalNav.setVisibility(View.VISIBLE);
                                DetailPostureHost liveHost = sActiveHost.get();
                                if (liveHost != null
                                        && liveHost.a == a
                                        && liveHost.generation == a.generation
                                        && liveHost.lastPlayingInline) {
                                    liveHost.syncInlineDisplayState();
                                }
                            });
            if (slot.getVisibility() == View.VISIBLE
                    && host != null
                    && host.a == a
                    && host.generation == a.generation) {
                host.syncInlineDisplayState();
            }
        } else if (host != null && host.a == a && host.activeSpec != null) {
            int safeT = Math.max(getStatusBarHeight(a), host.activeSpec.combinedSafeInsetsPx.top);
            int targetW =
                    host.currentLayoutKind == DETAIL_KIND_TWO_PANE
                            ? Math.max(a.dp(180), host.lastHeroStageWidthPx)
                            : host.activeSpec.windowWidthPx;
            int targetH =
                    host.currentLayoutKind == DETAIL_KIND_TABLETOP
                            ? Math.max(a.dp(180), host.activeSpec.detailTopMediaPaneHeightPx)
                            : Math.max(
                                    a.dp(180),
                                    Math.min(
                                            Math.round(host.activeSpec.windowHeightPx * 0.48f),
                                            Math.round(targetW * 9f / 16f) + safeT));
            rebindLiveInlinePlayer(
                    a,
                    slot,
                    targetW,
                    targetH,
                    host.currentLayoutKind == DETAIL_KIND_TABLETOP ? 0 : safeT);
        }
        return a.inlinePlayer;
    }

    static void bindTouchFeedback(View v) {
        MobileMotion.bindPress(v, 0.95f);
    }

    static GradientDrawable glassBg(
            MainActivity a, int fillColor, int strokeColor, float radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(a.dp(radiusDp));
        gd.setStroke(Math.max(1, a.dp(0.8f)), strokeColor);
        return gd;
    }

    static int getStatusBarHeight(MainActivity a) {
        return a.statusBarHeight();
    }

    static int defaultAmbientForTitle(String title) {
        int[] palette = {
            0xFF1A2A22, // Deep pine
            0xFF182436, // Deep midnight blue
            0xFF281C32, // Deep plum
            0xFF2C2018, // Deep warm umber
            0xFF162C2E, // Deep teal
            0xFF291C24 // Deep burgundy
        };
        int h = title == null ? 0 : Math.abs(title.hashCode());
        return palette[h % palette.length];
    }

    static int extractAmbientColor(Bitmap bmp, int fallback) {
        if (bmp == null || bmp.isRecycled() || bmp.getWidth() < 4 || bmp.getHeight() < 4) {
            return fallback;
        }
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        long rSum = 0, gSum = 0, bSum = 0, weightSum = 0;
        int startY = (int) (h * 0.35f);
        int stepX = Math.max(1, w / 24);
        int stepY = Math.max(1, (h - startY) / 24);
        float[] hsv = new float[3];
        for (int y = startY; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int c = bmp.getPixel(x, y);
                int alpha = Color.alpha(c);
                if (alpha < 128) continue;
                Color.colorToHSV(c, hsv);
                long weight = 1 + (long) (hsv[1] * 8f);
                if (hsv[2] > 0.12f && hsv[2] < 0.92f) weight += 3;
                rSum += Color.red(c) * weight;
                gSum += Color.green(c) * weight;
                bSum += Color.blue(c) * weight;
                weightSum += weight;
            }
        }
        if (weightSum <= 0) return fallback;
        int r = (int) (rSum / weightSum);
        int g = (int) (gSum / weightSum);
        int b = (int) (bSum / weightSum);
        Color.RGBToHSV(r, g, b, hsv);
        if (hsv[1] < 0.22f && hsv[1] > 0.04f) {
            hsv[1] = 0.28f;
        } else {
            hsv[1] = Math.min(0.65f, hsv[1] * 1.15f);
        }
        hsv[2] = Math.max(0.16f, Math.min(0.26f, hsv[2] * 0.40f));
        return Color.HSVToColor(hsv);
    }

    static final class EpisodeDisplay {
        final String cleanTitle;
        final String specBadge;

        EpisodeDisplay(String cleanTitle, String specBadge) {
            this.cleanTitle = cleanTitle;
            this.specBadge = specBadge;
        }
    }

    /**
     * Pure-JVM lock-state gate for episode-name cleaning: when AI Lab is locked, masks a stored
     * mode {@code 2} (AI deep clean) down to {@code 0} (local regex clean) WITHOUT erasing the
     * persisted preference, so re-unlocking AI Lab automatically restores the user's prior choice.
     */
    static int effectiveEpisodeCleanMode(int storedMode, boolean aiUnlocked) {
        if (storedMode == 2 && !aiUnlocked) return 0;
        return storedMode;
    }

    static String episodeCleanPillLabel(int storedMode, boolean aiUnlocked) {
        int eff = effectiveEpisodeCleanMode(storedMode, aiUnlocked);
        return eff == 2 ? "AI净化" : (eff == 0 ? "净化" : "原集名");
    }

    static int nextEpisodeCleanMode(int storedMode, boolean aiUnlocked, boolean aiConfigured) {
        int eff = effectiveEpisodeCleanMode(storedMode, aiUnlocked);
        if (!aiUnlocked || !aiConfigured) {
            return eff == 0 ? 1 : 0;
        }
        return eff == 0 ? 2 : (eff == 2 ? 1 : 0);
    }

    static EpisodeDisplay parseEpisodeDisplay(String rawName, int epNumber) {
        MainActivity act = MainActivity.activeActivity;
        boolean aiUnlocked = act != null && !act.isTvDevice() && AiBetaGate.isUnlocked(act);
        int storedMode =
                act != null && !act.isTvDevice()
                        ? act.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 0)
                        : 0;
        return parseEpisodeDisplay(rawName, epNumber, aiUnlocked, storedMode);
    }

    static EpisodeDisplay parseEpisodeDisplay(
            String rawName, int epNumber, boolean aiUnlocked, int storedMode) {
        int cleanMode = effectiveEpisodeCleanMode(storedMode, aiUnlocked);
        if (cleanMode == 1) {
            String raw =
                    rawName == null || rawName.trim().isEmpty() ? ("E" + epNumber) : rawName.trim();
            return new EpisodeDisplay(raw, null);
        }
        if (cleanMode == 2 && rawName != null && activeAiEpisodeTitles.containsKey(rawName)) {
            EpisodeNameCleaner.CleanedEpisode base =
                    EpisodeNameCleaner.clean(rawName, "", epNumber);
            return new EpisodeDisplay(activeAiEpisodeTitles.get(rawName), base.specBadge);
        }
        EpisodeNameCleaner.CleanedEpisode c = EpisodeNameCleaner.clean(rawName, "", epNumber);
        String label =
                (c.subtitle != null && !c.subtitle.isEmpty() && !c.shortLabel.contains(c.subtitle))
                        ? (c.shortLabel + " " + c.subtitle)
                        : c.shortLabel;
        return new EpisodeDisplay(label, c.specBadge);
    }

    /** API-23-safe gate predicate evaluated once per episode-list render pass. */
    interface GateCheck {
        boolean isUnlocked();
    }

    /**
     * Pure-JVM episode display batch renderer: evaluates {@code gateCheck} strictly ONCE per render
     * pass regardless of whether the episode list has 50 or 200 items, avoiding O(N) Ed25519
     * signature verification on the UI thread.
     */
    static List<EpisodeDisplay> formatEpisodeDisplaysForRender(
            List<Cms.Episode> episodes, int storedMode, GateCheck gateCheck) {
        List<EpisodeDisplay> out = new ArrayList<>();
        if (episodes == null || episodes.isEmpty()) return out;
        boolean aiUnlocked = gateCheck != null && gateCheck.isUnlocked();
        for (int i = 0; i < episodes.size(); i++) {
            Cms.Episode ep = episodes.get(i);
            String name = ep == null ? "" : ep.name;
            out.add(parseEpisodeDisplay(name, i + 1, aiUnlocked, storedMode));
        }
        return out;
    }

    static String formatPlayEpisodeLabel(String rawName, int epNumber) {
        return formatPlayEpisodeLabel(parseEpisodeDisplay(rawName, epNumber), epNumber);
    }

    static String formatPlayEpisodeLabel(
            String rawName, int epNumber, boolean aiUnlocked, int storedMode) {
        return formatPlayEpisodeLabel(
                parseEpisodeDisplay(rawName, epNumber, aiUnlocked, storedMode), epNumber);
    }

    private static final Pattern PLAY_LABEL_CN_EP_PATTERN =
            Pattern.compile("第\\s*([一二三四五六七八九十百零两\\d]+)\\s*([集话期篇])");
    private static final Pattern PLAY_LABEL_ENUM_PATTERN = Pattern.compile("(?i)^[Ee]\\d+$");
    private static final Pattern PLAY_LABEL_CODEC_PATTERN =
            Pattern.compile(
                    "(?i).*(1080|2160|720|4k|web|h264|h265|x264|x265|ddp|aac|hdr|dv|remux|bluray).*");

    private static String formatPlayEpisodeLabel(EpisodeDisplay disp, int epNumber) {
        String clean = disp.cleanTitle == null ? "" : disp.cleanTitle.trim();
        Matcher mEp = PLAY_LABEL_CN_EP_PATTERN.matcher(clean);
        if (mEp.find()) {
            return "第 " + mEp.group(1) + " " + mEp.group(2);
        }
        if (PLAY_LABEL_ENUM_PATTERN.matcher(clean).matches()) {
            return "第 " + epNumber + " 集";
        }
        if (clean.length() > 10
                || clean.contains(".")
                || PLAY_LABEL_CODEC_PATTERN.matcher(clean).matches()) {
            return "第 " + epNumber + " 集";
        }
        return clean.isEmpty() ? ("第 " + epNumber + " 集") : clean;
    }

    /**
     * Pure-JVM poster-edge color diffusion palette for Detail's fixed portrait backdrop so the
     * upper poster dissolves organically into its genuine lower-edge hue and diffuses smoothly into
     * the lower content region both at rest and while scrolling up — zero abrupt white boundary.
     */
    static final class DetailDiffusionPalette {
        final int seamColor;
        final int midDiffusionColor;
        final int softMistColor;
        final int auraColor;
        final int scrollVeilTopColor;

        DetailDiffusionPalette(
                int seamColor,
                int midDiffusionColor,
                int softMistColor,
                int auraColor,
                int scrollVeilTopColor) {
            this.seamColor = seamColor;
            this.midDiffusionColor = midDiffusionColor;
            this.softMistColor = softMistColor;
            this.auraColor = auraColor;
            this.scrollVeilTopColor = scrollVeilTopColor;
        }
    }

    static DetailDiffusionPalette computeDetailScrollDiffusion(
            int edgeSeed, int bgCanvas, boolean isDark, float scrollMix) {
        float clampedScroll = Math.max(0f, Math.min(1f, scrollMix));
        // Always extend the poster's authentic lower-edge hue all the way to the bottom edge
        // of the Detail viewport in BOTH Light & Dark themes — never washing out to stark theme
        // white. Deepens gently toward a velvet cinema floor for crisp luminous foreground ink.
        int richEdge = MobileHomePage.resolveHeroEdgeDiffusionColor(edgeSeed, true);
        int rawOpaque = (edgeSeed & 0x00FFFFFF) | 0xFF000000;
        int deepBase = isDark ? 0xFF0A0C12 : 0xFF111520;
        int deepFloor = MobileTheme.blend(richEdge, deepBase, isDark ? 0.42f : 0.28f);
        int seam = MobileTheme.blend(richEdge, deepFloor, clampedScroll * 0.26f);
        int mid = MobileTheme.blend(seam, deepFloor, 0.44f + clampedScroll * 0.16f);
        int soft = deepFloor;
        int aura = MobileTheme.blend(richEdge, rawOpaque, 0.30f);
        int veilTop = MobileTheme.blend(richEdge, deepFloor, 0.36f + clampedScroll * 0.38f);
        return new DetailDiffusionPalette(seam, mid, soft, aura, veilTop);
    }

    /**
     * Full-screen portrait backdrop canvas that renders: 1. Day/Night semantic {@code bgCanvas}
     * below the poster hero 2. Full-bleed poster from physical y=0 with cinematic dark top & bottom
     * readability scrims so white overlay titles and floating nav buttons remain sharp over any
     * poster artwork 3. Smooth scroll-driven blur & seamless poster-edge color diffusion when
     * scrolling into the episode list (zero abrupt horizontal cutoff into pure white).
     */
    static final class PortraitBackdropView extends View {
        private final MainActivity a;
        private int posterWindowHeight;
        private final int topScrimHeight;
        private int ambientColor;
        private int lowerEdgeColor;
        private Bitmap rawBitmap;
        private Bitmap blurredBitmap;
        private boolean inlinePoster;
        private int scrollOffsetPx = 0;
        private float scrollProgress = 0f;
        private int blurStartY;
        private int revision = 0;

        private final Paint bitmapPaint =
                new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint radialBloomPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix drawMatrix = new Matrix();

        PortraitBackdropView(
                MainActivity activity,
                int posterWindowHeight,
                int topScrimHeight,
                int initAmbient) {
            super(activity);
            this.a = activity;
            this.posterWindowHeight = posterWindowHeight;
            this.topScrimHeight = topScrimHeight;
            this.ambientColor = initAmbient;
            this.lowerEdgeColor = initAmbient;
            this.blurStartY = Math.round(posterWindowHeight * 0.56f);
            maskPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        }

        void setActiveHeroHeightPx(int heroHeightPx) {
            int next = Math.max(a.dp(180), heroHeightPx);
            if (this.posterWindowHeight != next) {
                this.posterWindowHeight = next;
                this.blurStartY = Math.round(next * 0.56f);
                invalidate();
            }
        }

        void setLowerEdgeSeedColor(int edgeSeed) {
            if (this.lowerEdgeColor != edgeSeed) {
                this.lowerEdgeColor = edgeSeed;
                invalidate();
            }
        }

        int currentEffectiveAtmosphereColor() {
            MobileTheme.Palette p = MobileTheme.of(a);
            int seed = lowerEdgeColor != 0 ? lowerEdgeColor : ambientColor;
            float scrollMix =
                    MobileHomePage.computeScrollBackgroundTransition(
                            scrollOffsetPx, Math.max(1, posterWindowHeight));
            return computeDetailScrollDiffusion(seed, p.bgCanvas, p.isDark, scrollMix).seamColor;
        }

        int currentDeepFloorColor() {
            MobileTheme.Palette p = MobileTheme.of(a);
            int seed = lowerEdgeColor != 0 ? lowerEdgeColor : ambientColor;
            return computeDetailScrollDiffusion(seed, p.bgCanvas, p.isDark, 0f).softMistColor;
        }

        DetailDiffusionPalette currentDiffusionPalette() {
            MobileTheme.Palette p = MobileTheme.of(a);
            int seed = lowerEdgeColor != 0 ? lowerEdgeColor : ambientColor;
            float scrollMix =
                    MobileHomePage.computeScrollBackgroundTransition(
                            scrollOffsetPx, Math.max(1, posterWindowHeight));
            return computeDetailScrollDiffusion(seed, p.bgCanvas, p.isDark, scrollMix);
        }

        private boolean parallaxRegistered = false;
        private float depthNormX = 0f;
        private float depthNormY = 0f;
        private final float[] depthShiftTmp = new float[2];
        private final MobileGravityParallax.Listener depthListener = this::onParallaxTilt;

        private void onParallaxTilt(float nx, float ny) {
            if (inlinePoster || MobileMotion.isReduced(a)) return;
            depthNormX = nx;
            depthNormY = ny;
            invalidate();
        }

        private void syncDepthParallaxRegistration() {
            boolean want =
                    !inlinePoster
                            && !MobileMotion.isReduced(a)
                            && getWindowVisibility() == View.VISIBLE
                            && UiCompat.isAttached(this);
            if (want && !parallaxRegistered) {
                try {
                    MobileGravityParallax.register(a, depthListener);
                    parallaxRegistered = true;
                } catch (Throwable ignored) {
                    parallaxRegistered = false;
                }
            } else if (!want && parallaxRegistered) {
                parallaxRegistered = false;
                depthNormX = 0f;
                depthNormY = 0f;
                try {
                    MobileGravityParallax.unregister(depthListener);
                } catch (Throwable ignored) {
                }
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncDepthParallaxRegistration();
        }

        @Override
        protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncDepthParallaxRegistration();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (parallaxRegistered) {
                parallaxRegistered = false;
                try {
                    MobileGravityParallax.unregister(depthListener);
                } catch (Throwable ignored) {
                }
            }
            depthNormX = 0f;
            depthNormY = 0f;
            super.onDetachedFromWindow();
        }

        void setInlinePoster(boolean inline) {
            inlinePoster = inline;
            syncDepthParallaxRegistration();
            invalidate();
        }

        void setBlurStartY(int y) {
            int clamped = Math.max(a.dp(120), Math.min(posterWindowHeight - a.dp(40), y));
            if (Math.abs(clamped - blurStartY) > a.dp(2)) {
                blurStartY = clamped;
                invalidate();
            }
        }

        void setScrollOffset(int scrollY) {
            int clampedY = Math.max(0, scrollY);
            float next = computeBackdropScrollVeil(clampedY, Math.max(1, a.dp(270)));
            if (Math.abs(clampedY - scrollOffsetPx) >= 1
                    || Math.abs(next - scrollProgress) > 0.006f) {
                scrollOffsetPx = clampedY;
                scrollProgress = next;
                invalidate();
            }
        }

        void setPosterBitmap(Bitmap bmp, Runnable onAmbientChanged) {
            this.rawBitmap = bmp;
            final int token = ++revision;
            final int gen = a.generation;
            if (bmp == null) {
                blurredBitmap = null;
                invalidate();
                return;
            }
            // Keep poster 100% razor-sharp like Home Hero (no frosted box-blur smudge band);
            // extract genuine ambient & lower-edge colors off the UI thread.
            blurredBitmap = null;
            a.artwork.execute(
                    () -> {
                        int extracted = extractAmbientColor(bmp, ambientColor);
                        final int extractedLower =
                                MobileHomePage.extractHeroLowerBandColor(bmp, extracted);
                        a.ui.post(
                                () -> {
                                    if (token != revision
                                            || gen != a.generation
                                            || a.isFinishing()) {
                                        return;
                                    }
                                    ambientColor = extracted;
                                    lowerEdgeColor = extractedLower;
                                    if (onAmbientChanged != null) onAmbientChanged.run();
                                    invalidate();
                                });
                    });
            invalidate();
        }

        int getAmbientColor() {
            return ambientColor;
        }

        Bitmap getPosterBitmap() {
            return rawBitmap;
        }

        private void configureCenterCropMatrix(Bitmap bmp, int targetW, int targetH) {
            drawMatrix.reset();
            float bw = bmp.getWidth();
            float bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0 || targetW <= 0 || targetH <= 0) return;
            boolean applyDepth = !inlinePoster && !MobileMotion.isReduced(a);
            float baseScale = Math.max(targetW / bw, targetH / bh);
            float scale = applyDepth ? (baseScale * 1.075f) : baseScale;
            float drawW = bw * scale;
            float drawH = bh * scale;
            float dx = (targetW - drawW) * 0.5f;
            float dy = (targetH - drawH) * 0.24f;
            if (applyDepth) {
                MobileGravityParallax.computeParallaxShift(
                        depthNormX, depthNormY, -a.dp(13.5f), -a.dp(9.0f), depthShiftTmp);
                float maxShiftRight = Math.max(0f, -dx);
                float maxShiftLeft = Math.max(0f, dx + drawW - targetW);
                float maxShiftDown = Math.max(0f, -dy);
                float maxShiftUp = Math.max(0f, dy + drawH - targetH);
                dx += Math.max(-maxShiftLeft, Math.min(maxShiftRight, depthShiftTmp[0]));
                dy += Math.max(-maxShiftUp, Math.min(maxShiftDown, depthShiftTmp[1]));
            }
            drawMatrix.setScale(scale, scale);
            drawMatrix.postTranslate(dx, dy);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            if (inlinePoster) {
                canvas.drawColor(ambientColor);
                if (rawBitmap != null && !rawBitmap.isRecycled()) {
                    configureCenterCropMatrix(rawBitmap, w, h);
                    bitmapPaint.setAlpha(255);
                    canvas.drawBitmap(rawBitmap, drawMatrix, bitmapPaint);
                }
                return;
            }

            MobileTheme.Palette p = MobileTheme.of(a);
            int seed = lowerEdgeColor != 0 ? lowerEdgeColor : ambientColor;
            float scrollMix =
                    MobileHomePage.computeScrollBackgroundTransition(
                            scrollOffsetPx, Math.max(1, posterWindowHeight));
            DetailDiffusionPalette diff =
                    computeDetailScrollDiffusion(seed, p.bgCanvas, p.isDark, scrollMix);
            int dissolveTarget = diff.seamColor;
            int scrimBase = p.isDark ? dissolveTarget : diff.seamColor;

            // Full-height poster-extended cinema backdrop: poster stays anchored & 100% razor-sharp
            // with ZERO frosted blur band, melts seamlessly into its real lower-edge hue at y =
            // winH,
            // and extends that poster color all the way to the very bottom edge (never turning
            // white!).
            canvas.drawColor(diff.softMistColor);

            int winH = Math.max(1, posterWindowHeight);
            int bloomLen = Math.max(a.dp(460), Math.max(0, h - winH));

            gradientPaint.setShader(null);
            gradientPaint.setColor(scrimBase);
            canvas.drawRect(0, 0, w, winH, gradientPaint);

            if (rawBitmap != null && !rawBitmap.isRecycled()) {
                canvas.save();
                canvas.clipRect(0, 0, w, winH);
                configureCenterCropMatrix(rawBitmap, w, winH);
                bitmapPaint.setAlpha(255);
                canvas.drawBitmap(rawBitmap, drawMatrix, bitmapPaint);
                canvas.restore();
            }

            if (topScrimHeight > 0) {
                gradientPaint.setShader(
                        new LinearGradient(
                                0,
                                0,
                                0,
                                topScrimHeight + a.dp(32),
                                new int[] {
                                    withAlpha(0x0A0B0E, 140),
                                    withAlpha(0x0A0B0E, 52),
                                    Color.TRANSPARENT
                                },
                                new float[] {0f, 0.55f, 1f},
                                Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, w, topScrimHeight + a.dp(32), gradientPaint);
                gradientPaint.setShader(null);
            }

            // 1. Clean Poster Bottom Edge Dissolve (53%..100% winH) matching Home Hero: melts the
            //    crisp poster directly into poster-derived `dissolveTarget` at y = winH.
            int lockTop = Math.max(0, Math.round(winH * 0.53f));
            gradientPaint.setShader(
                    new LinearGradient(
                            0,
                            lockTop,
                            0,
                            winH,
                            new int[] {
                                Color.TRANSPARENT,
                                withAlpha(dissolveTarget, 10),
                                withAlpha(dissolveTarget, 32),
                                withAlpha(dissolveTarget, 68),
                                withAlpha(dissolveTarget, 118),
                                withAlpha(dissolveTarget, 174),
                                withAlpha(dissolveTarget, 220),
                                withAlpha(dissolveTarget, 246),
                                withAlpha(dissolveTarget, 255)
                            },
                            new float[] {0f, 0.14f, 0.28f, 0.42f, 0.56f, 0.70f, 0.83f, 0.93f, 1f},
                            Shader.TileMode.CLAMP));
            canvas.drawRect(0, lockTop, w, winH, gradientPaint);
            gradientPaint.setShader(null);

            // 2. Continuous Full-Viewport Poster-Edge Extension (winH .. bottom): begins at 100%
            //    bit-identical `dissolveTarget` at y = winH and extends organically all the way to
            //    the very bottom edge (`diff.softMistColor`), never fading to theme white.
            int bloomBottom = Math.max(h, winH + bloomLen);
            if (bloomBottom > winH) {
                gradientPaint.setShader(
                        new LinearGradient(
                                0,
                                winH,
                                0,
                                bloomBottom,
                                new int[] {
                                    withAlpha(dissolveTarget, 255),
                                    withAlpha(
                                            MobileTheme.blend(
                                                    dissolveTarget, diff.midDiffusionColor, 0.42f),
                                            255),
                                    withAlpha(diff.midDiffusionColor, 255),
                                    withAlpha(
                                            MobileTheme.blend(
                                                    diff.midDiffusionColor,
                                                    diff.softMistColor,
                                                    0.58f),
                                            255),
                                    withAlpha(diff.softMistColor, 255)
                                },
                                new float[] {0f, 0.22f, 0.48f, 0.76f, 1f},
                                Shader.TileMode.CLAMP));
                canvas.drawRect(0, winH, w, bloomBottom, gradientPaint);
                gradientPaint.setShader(null);
            }

            // 3. Progressive full-viewport poster-tinted atmospheric veil on scroll: softly blends
            //    the fixed crisp upper poster into the continuous poster velvet floor while keeping
            //    scrolled episodes rich & cohesive (never washing out to white).
            float scrollVeil =
                    computeBackdropScrollVeil(
                            scrollOffsetPx, Math.max(1, Math.round(winH * 0.95f)));
            if (scrollVeil > 0.005f) {
                float smoothVeil = scrollVeil * scrollVeil * (3f - 2f * scrollVeil);
                int topAlpha = Math.round(Math.min(1f, smoothVeil) * 232f);
                int midAlpha = Math.round(Math.min(1f, smoothVeil * 1.06f) * 244f);
                int botAlpha = Math.round(Math.min(1f, smoothVeil * 1.12f) * 255f);
                gradientPaint.setShader(
                        new LinearGradient(
                                0,
                                0,
                                0,
                                h,
                                new int[] {
                                    withAlpha(diff.scrollVeilTopColor, topAlpha),
                                    withAlpha(
                                            MobileTheme.blend(
                                                    diff.scrollVeilTopColor,
                                                    diff.softMistColor,
                                                    0.52f),
                                            midAlpha),
                                    withAlpha(diff.softMistColor, botAlpha)
                                },
                                new float[] {0f, 0.48f, 1f},
                                Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, w, h, gradientPaint);
                gradientPaint.setShader(null);
            }
        }

        private static int withAlpha(int rgb, int alpha) {
            return (Math.max(0, Math.min(255, alpha)) << 24) | (rgb & 0x00FFFFFF);
        }
    }

    /**
     * Hidden ImageView hook passed to {@code a.poster(url, proxyImage, true)} so whenever
     * MainActivity's artwork loader finishes decoding the poster Bitmap, it feeds {@link
     * PortraitBackdropView}.
     */
    /**
     * Resolution-monotone gate for detail posters: prevents a slower low-resolution CMS thumbnail
     * from overwriting an already-applied HD portrait poster.
     */
    static boolean shouldAcceptPosterBitmap(
            int curW, int curH, int newW, int newH, boolean newIsHd) {
        if (newW <= 0 || newH <= 0) return false;
        if (curW <= 0 || curH <= 0) return true;
        long curArea = (long) curW * (long) curH;
        long newArea = (long) newW * (long) newH;
        if (newArea < curArea) return false;
        return newArea > Math.round(curArea * 1.05) || (newIsHd && newArea >= curArea);
    }

    /**
     * Textless-aware poster acceptance gate: a crisp official textless TMDB poster ({@code >=
     * 480x640}) always upgrades a texted CMS/Douban poster (even when the texted poster had larger
     * raw pixel dimensions such as 1080x1600 vs w780 780x1170), and once a pure textless poster is
     * applied, texted fallback posters never overwrite it.
     */
    static boolean shouldAcceptPosterBitmap(
            int curW,
            int curH,
            boolean curIsTextless,
            int newW,
            int newH,
            boolean newIsHd,
            boolean newIsTextless) {
        if (newW <= 0 || newH <= 0) return false;
        if (curW <= 0 || curH <= 0) return true;
        if (newIsTextless && !curIsTextless && newW >= 480 && newH >= 640) {
            return true;
        }
        if (curIsTextless && !newIsTextless) {
            return false;
        }
        return shouldAcceptPosterBitmap(curW, curH, newW, newH, newIsHd);
    }

    /** UI thread only. A preview must not supersede its own pending landscape request. */
    static final class ArtworkBinding {
        private long generation;
        private boolean landscapeApplied;
        private boolean wide;

        void begin(long generation, boolean preferLandscape) {
            this.generation = generation;
            wide = preferLandscape;
            if (!wide) landscapeApplied = false;
        }

        boolean accept(long candidate, boolean landscape) {
            if (candidate != generation || (landscapeApplied && !landscape)) return false;
            landscapeApplied = wide && landscape;
            return true;
        }

        long previewGeneration() {
            return landscapeApplied ? -1 : generation;
        }
    }

    static final class PosterHookImageView extends ImageView {
        private final PortraitBackdropView target;
        private final Runnable onLoaded;
        final int targetW;
        final int targetH;
        private int bestW;
        private int bestH;
        private boolean bestIsTextless;

        PosterHookImageView(MainActivity a, PortraitBackdropView target, Runnable onLoaded) {
            super(a);
            this.target = target;
            this.onLoaded = onLoaded;
            setScaleType(ScaleType.CENTER_CROP);
            this.targetW = Math.max(1080, a.windowWidth());
            this.targetH = Math.max(1620, Math.round(targetW * 1.5f));
            setLayoutParams(new FrameLayout.LayoutParams(targetW, targetH));
            layout(0, 0, targetW, targetH);
        }

        void applyPosterBitmap(Bitmap bm, boolean isHd) {
            applyPosterBitmap(bm, isHd, false);
        }

        void applyPosterBitmap(Bitmap bm, boolean isHd, boolean isTextless) {
            if (bm == null || bm.isRecycled()) return;
            int w = bm.getWidth();
            int h = bm.getHeight();
            if (!shouldAcceptPosterBitmap(bestW, bestH, bestIsTextless, w, h, isHd, isTextless)) {
                return;
            }
            bestW = w;
            bestH = h;
            bestIsTextless = isTextless;
            super.setImageBitmap(bm);
            target.setPosterBitmap(bm, onLoaded);
        }

        @Override
        public void setImageBitmap(Bitmap bm) {
            applyPosterBitmap(bm, false);
        }
    }

    static void refreshEpisodeStillBitmaps(View v, Bitmap hdBmp) {
        if (v == null || hdBmp == null || hdBmp.isRecycled()) return;
        if (v instanceof EpisodeStillCropView) {
            EpisodeStillCropView cropView = (EpisodeStillCropView) v;
            if (!cropView.hasCustomStill()) {
                cropView.setImageBitmap(hdBmp);
            }
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                refreshEpisodeStillBitmaps(vg.getChildAt(i), hdBmp);
            }
        }
    }

    private static final Pattern STILL_EP_CN_PATTERN =
            Pattern.compile(
                    "(?i)^(?:第\\s*[一二三四五六七八九十百零两0-9]+\\s*季\\s*)?第\\s*([一二三四五六七八九十百零两0-9]{1,5})\\s*[集话期](?:$|\\W).*");
    private static final Pattern STILL_EP_LATIN_PATTERN =
            Pattern.compile("(?i)^(?:S\\d{1,2}\\s*[._ -]?)?EP?\\s*0*([1-9]\\d{0,3})(?:$|\\W).*");
    private static final Pattern STILL_EP_BARE_PATTERN = Pattern.compile("^0*([1-9]\\d{0,2})$");
    private static final Pattern STILL_EP_EMBED_SEASON_EP =
            Pattern.compile(
                    "(?i)(?:^|[^a-z0-9])S\\d{1,2}\\s*[._ -]?E0*([1-9]\\d{0,3})(?:$|[^0-9])");
    private static final Pattern STILL_EP_EMBED_EP =
            Pattern.compile("(?i)(?:^|[^a-z0-9])EP?\\s*0*([1-9]\\d{0,3})(?:$|[^0-9a-z])");
    private static final Pattern STILL_EP_EMBED_CN =
            Pattern.compile("第\\s*([一二三四五六七八九十百零两0-9]{1,5})\\s*[集话期]");
    private static final Pattern STILL_EP_MEDIA_EXT =
            Pattern.compile("(?i)\\.(?:mp4|mkv|ts|m2ts|avi|mov|flv|wmv|webm|rmvb|mpg|mpeg)$");
    private static final Pattern STILL_EP_SKIP_PATTERN =
            Pattern.compile("(?i).*(预告|花絮|彩蛋|特辑|番外|先导|特别篇|SP\\d*|OVA|PV).*");
    private static final Pattern GENERIC_EP_NAME_PATTERN =
            Pattern.compile(
                    "(?i)^(?:第\\s*[一二两三四五六七八九十百零〇0-9]+\\s*[集话期]|Episode\\s*\\d+|EP?\\s*0*\\d+|\\d+)$");

    /**
     * Pure-JVM episode number resolution for matching per-episode TMDB stills, titles, and
     * overviews even when a line is sorted newest-first, offset, or uses netdisk prefixes such as
     * {@code 【韩剧】 01} / {@code [1.74GB] F- 01.mp4} / {@code [LIBVIO]求婚大作战日版02}. Returns {@code -1}
     * for previews/extras.
     */
    static int extractIntrinsicEpisodeNumber(Cms.Episode ep, String workTitle) {
        if (ep == null || ep.name == null) return -1;
        String label = ep.name.trim();
        if (label.isEmpty() || STILL_EP_SKIP_PATTERN.matcher(label).matches()) return -1;
        for (Pattern pat :
                new Pattern[] {
                    STILL_EP_CN_PATTERN, STILL_EP_LATIN_PATTERN, STILL_EP_BARE_PATTERN
                }) {
            Matcher m = pat.matcher(label);
            if (m.matches()) {
                int n = EpisodeNameCleaner.parseChineseInt(m.group(1), 0);
                if (n > 0) return n;
            }
        }
        for (Pattern pat :
                new Pattern[] {
                    STILL_EP_EMBED_SEASON_EP, STILL_EP_EMBED_CN, STILL_EP_EMBED_EP
                }) {
            Matcher m = pat.matcher(label);
            if (m.find()) {
                int n = EpisodeNameCleaner.parseChineseInt(m.group(1), 0);
                if (n > 0) return n;
            }
        }
        String stripped = STILL_EP_MEDIA_EXT.matcher(label).replaceFirst("").trim();
        int trailingEp = EpisodeNameCleaner.extractTrailingEpisodeNumber(stripped, workTitle);
        return trailingEp > 0 ? trailingEp : -1;
    }

    /**
     * Normalizes each multi-episode line into natural ascending {@code (season, episode)} order
     * when episodes arrive unsorted from netdisk/CMS directories, keeping unnumbered trailers/SPs
     * stably at the tail so default ascending display and the {@code ↑↓} toggle are deterministic.
     */
    static void normalizeVideoLinesEpisodeOrder(Cms.Video video) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return;
        final String workTitle = video.title == null ? "" : video.title;
        for (Cms.Line line : video.lines) {
            if (line == null || line.episodes == null || line.episodes.size() < 2) continue;
            final int n = line.episodes.size();
            final long[] sortKeys = new long[n];
            int parsedCount = 0;
            java.util.Set<Long> distinctKeys = new java.util.HashSet<>();
            boolean alreadySorted = true;
            long prevKey = Long.MIN_VALUE;
            for (int i = 0; i < n; i++) {
                Cms.Episode ep = line.episodes.get(i);
                int epNum = extractIntrinsicEpisodeNumber(ep, workTitle);
                long key;
                if (epNum > 0) {
                    EpisodeNameCleaner.CleanedEpisode ce =
                            EpisodeNameCleaner.clean(
                                    ep != null ? ep.name : "", workTitle, epNum);
                    int season = ce.seasonNumber > 0 ? ce.seasonNumber : 1;
                    key = ((long) season << 32) | (epNum & 0xFFFFFFFFL);
                    parsedCount++;
                    distinctKeys.add(key);
                } else {
                    key = Long.MAX_VALUE;
                }
                sortKeys[i] = key;
                if (key < prevKey) {
                    alreadySorted = false;
                }
                prevKey = key;
            }
            if (alreadySorted || parsedCount < 2 || distinctKeys.size() < 2 || parsedCount * 2 < n) {
                continue;
            }
            Integer[] indices = new Integer[n];
            for (int i = 0; i < n; i++) indices[i] = i;
            java.util.Arrays.sort(
                    indices,
                    (ia, ib) -> {
                        int cmp = Long.compare(sortKeys[ia], sortKeys[ib]);
                        return cmp != 0 ? cmp : Integer.compare(ia, ib);
                    });
            List<Cms.Episode> sorted = new ArrayList<>(n);
            for (int idx : indices) {
                sorted.add(line.episodes.get(idx));
            }
            line.episodes.clear();
            line.episodes.addAll(sorted);
        }
    }

    static int resolveEpisodeNumberForStill(Cms.Episode ep, int posIdx, int offset) {
        return resolveEpisodeNumberForStill(ep, posIdx, offset, "");
    }

    static int resolveEpisodeNumberForStill(
            Cms.Episode ep, int posIdx, int offset, String workTitle) {
        String label = ep != null && ep.name != null ? ep.name.trim() : "";
        if (!label.isEmpty() && STILL_EP_SKIP_PATTERN.matcher(label).matches()) return -1;
        int intrinsic = extractIntrinsicEpisodeNumber(ep, workTitle);
        if (intrinsic > 0) return Math.max(1, intrinsic + offset);
        return Math.max(1, posIdx + 1 + offset);
    }

    static String tmdbVideoKey(Cms.Site site, Cms.Video video) {
        String sKey = site != null && site.key != null ? site.key.trim() : "";
        String vId = video != null && video.id != null ? video.id.trim() : "";
        String vTitle = video != null && video.title != null ? video.title.trim() : "";
        return sKey + "|" + vId + "|" + vTitle;
    }

    static String resolveEpisodeDisplayTitle(
            int episodeNumber,
            String fallbackHeadline,
            boolean multiEpisode,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork,
            String workTitle,
            String rawEpName) {
        String official = MobileSeriesScrape.episodeTitle(boundWork, workTitle, rawEpName);
        if (!official.isEmpty() && !GENERIC_EP_NAME_PATTERN.matcher(official).matches()) {
            return official;
        }
        if (episodeNumber > 0 && boundWork != null) {
            org.json.JSONObject boundTitles = boundWork.optJSONObject("episodes");
            if (boundTitles != null) {
                String bt =
                        Cms.optSafeString(boundTitles, String.valueOf(episodeNumber), "").trim();
                if (!bt.isEmpty() && !GENERIC_EP_NAME_PATTERN.matcher(bt).matches()) {
                    return bt;
                }
            }
        }
        if (episodeNumber > 0 && episodes != null) {
            TmdbService.EpisodeStill tmdbEp = episodes.get(episodeNumber);
            if (tmdbEp != null && tmdbEp.name != null) {
                String name = tmdbEp.name.trim();
                if (!name.isEmpty() && !GENERIC_EP_NAME_PATTERN.matcher(name).matches()) {
                    return name;
                }
            }
        }
        return fallbackHeadline == null ? "" : fallbackHeadline;
    }

    static String resolveEpisodeDisplayOverview(
            int episodeNumber,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork,
            String workTitle,
            String rawEpName) {
        String official = MobileSeriesScrape.episodeOverview(boundWork, workTitle, rawEpName);
        if (!official.isEmpty()) {
            return sanitizeSynopsisText(official);
        }
        if (episodeNumber > 0 && boundWork != null) {
            org.json.JSONObject boundOverviews = boundWork.optJSONObject("episodeOverviews");
            if (boundOverviews != null) {
                String bo =
                        Cms.optSafeString(boundOverviews, String.valueOf(episodeNumber), "").trim();
                if (!bo.isEmpty()) {
                    return sanitizeSynopsisText(bo);
                }
            }
        }
        if (episodeNumber > 0 && episodes != null) {
            TmdbService.EpisodeStill tmdbEp = episodes.get(episodeNumber);
            if (tmdbEp != null && tmdbEp.overview != null && !tmdbEp.overview.trim().isEmpty()) {
                return sanitizeSynopsisText(tmdbEp.overview);
            }
        }
        return "";
    }

    static String formatEpisodeCardSubMeta(
            String yearPrefix,
            int displayPos,
            int episodeNumber,
            boolean multiEpisode,
            String specBadge,
            TmdbService.EpisodeStill tmdbEp) {
        StringBuilder sb = new StringBuilder();
        if (!multiEpisode) {
            if (yearPrefix != null && !yearPrefix.isEmpty()) sb.append(yearPrefix);
            sb.append("正片");
        } else {
            int shownNum = episodeNumber > 0 ? episodeNumber : Math.max(1, displayPos);
            boolean hasDetailFact =
                    tmdbEp != null
                            && (tmdbEp.runtimeMinutes > 0
                                    || (tmdbEp.airDate != null
                                            && !tmdbEp.airDate.trim().isEmpty()));
            if (!hasDetailFact && yearPrefix != null && !yearPrefix.isEmpty()) {
                sb.append(yearPrefix);
            }
            sb.append("第").append(shownNum).append("集");
            if (tmdbEp != null && tmdbEp.runtimeMinutes > 0) {
                sb.append(" · ").append(tmdbEp.runtimeMinutes).append("分钟");
            } else if (tmdbEp != null
                    && tmdbEp.airDate != null
                    && !tmdbEp.airDate.trim().isEmpty()) {
                sb.append(" · ").append(tmdbEp.airDate.trim());
            }
        }
        if (specBadge != null && !specBadge.trim().isEmpty()) {
            sb.append(" · ").append(specBadge.trim());
        }
        return sb.toString();
    }

    /**
     * Resolves the best available episode subtitle (manual scrape binding first, then live
     * auto-scraped TMDB season metadata for the active work) for full-screen player header &
     * episode switcher display.
     */
    static String resolveActiveEpisodeTitle(
            MainActivity a, Cms.Site site, Cms.Video video, Cms.Episode episode, int fallbackIdx) {
        if (video == null || episode == null) return "";
        org.json.JSONObject boundWork = a != null ? MobileSeriesScrape.load(a, site, video) : null;
        int offset = boundWork == null ? 0 : boundWork.optInt("offset", 0);
        int epNum =
                resolveEpisodeNumberForStill(
                        episode, Math.max(0, fallbackIdx), offset, video.title);
        Map<Integer, TmdbService.EpisodeStill> eps =
                tmdbVideoKey(site, video).equals(activeTmdbVideoKey) ? activeTmdbEpisodes : null;
        return resolveEpisodeDisplayTitle(
                epNum, "", true, eps, boundWork, video.title, episode.name);
    }

    static String resolveEpisodeStillUrl(
            int episodeNumber,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork) {
        if (episodeNumber <= 0) return "";
        if (episodes != null) {
            TmdbService.EpisodeStill tmdbEp = episodes.get(episodeNumber);
            if (tmdbEp != null && tmdbEp.stillUrl != null && !tmdbEp.stillUrl.trim().isEmpty()) {
                return tmdbEp.stillUrl.trim();
            }
        }
        if (boundWork != null) {
            org.json.JSONObject stills = boundWork.optJSONObject("episodeStills");
            if (stills != null) {
                String url = stills.optString(String.valueOf(episodeNumber), "").trim();
                if (!url.isEmpty()) return url;
            }
        }
        return "";
    }

    static void refreshEpisodeTmdbStills(
            MainActivity a,
            View v,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork) {
        refreshEpisodeTmdbStills(a, v, "", episodes, boundWork);
    }

    static void refreshEpisodeTmdbStills(
            MainActivity a,
            View v,
            String workTitle,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork) {
        if (a == null || v == null) return;
        refreshEpisodeStillViews(a, v, episodes, boundWork);
        View bodyHost = v.findViewWithTag("detail-episodes-body");
        if (bodyHost != null) {
            EpisodeSelectionState state = SELECTION_STATES.get(bodyHost);
            if (state != null) {
                for (EpisodeCardHolder holder : state.cards.values()) {
                    if (holder != null) {
                        holder.bindMetadata(a, workTitle, episodes, boundWork);
                    }
                }
            }
        }
    }

    private static void refreshEpisodeStillViews(
            MainActivity a,
            View v,
            Map<Integer, TmdbService.EpisodeStill> episodes,
            org.json.JSONObject boundWork) {
        if (a == null || v == null) return;
        if (v instanceof EpisodeStillCropView) {
            EpisodeStillCropView cropView = (EpisodeStillCropView) v;
            String url = resolveEpisodeStillUrl(cropView.getEpisodeNumber(), episodes, boundWork);
            if (!url.isEmpty()) {
                cropView.setCustomStillBound(true);
                a.poster(url, cropView, false);
            } else if (cropView.hasCustomStill()) {
                cropView.setTag(null);
                cropView.setCustomStillBound(false);
                View bdView = a.root != null ? a.root.findViewWithTag("detail-backdrop") : null;
                Bitmap posterBmp = MainActivity.extractDetailPosterBitmap(bdView);
                if (posterBmp != null && !posterBmp.isRecycled()) {
                    cropView.setImageBitmap(posterBmp);
                }
            }
            return;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                refreshEpisodeStillViews(a, vg.getChildAt(i), episodes, boundWork);
            }
        }
    }

    /**
     * 16:9 Episode Still ImageView that crops a subtle per-episode camera pan from the series
     * poster as fallback and switches to crisp centered 16:9 framing once a real TMDB episode still
     * is bound.
     */
    static final class EpisodeStillCropView extends ImageView {
        private final int epIndex;
        private final int episodeNumber;
        private final Matrix cropMatrix = new Matrix();
        private boolean customStillBound;

        EpisodeStillCropView(MainActivity a, int epIndex) {
            this(a, epIndex, epIndex + 1);
        }

        EpisodeStillCropView(MainActivity a, int epIndex, int episodeNumber) {
            super(a);
            this.epIndex = epIndex;
            this.episodeNumber = episodeNumber;
            setScaleType(ScaleType.MATRIX);
        }

        int getEpisodeNumber() {
            return episodeNumber;
        }

        void setCustomStillBound(boolean bound) {
            this.customStillBound = bound;
            updateCropMatrix(getWidth(), getHeight());
        }

        boolean hasCustomStill() {
            return customStillBound;
        }

        @Override
        protected boolean setFrame(int l, int t, int r, int b) {
            boolean changed = super.setFrame(l, t, r, b);
            updateCropMatrix(r - l, b - t);
            return changed;
        }

        @Override
        public void setImageBitmap(Bitmap bm) {
            super.setImageBitmap(bm);
            updateCropMatrix(getWidth(), getHeight());
        }

        private void updateCropMatrix(int vw, int vh) {
            if (getDrawable() == null || vw <= 0 || vh <= 0) return;
            int dw = getDrawable().getIntrinsicWidth();
            int dh = getDrawable().getIntrinsicHeight();
            if (dw <= 0 || dh <= 0) return;
            cropMatrix.reset();
            float baseScale = Math.max((float) vw / dw, (float) vh / dh);
            float scale =
                    customStillBound ? baseScale : baseScale * (1.04f + (epIndex % 4) * 0.03f);
            float ax;
            float ay;
            if (customStillBound) {
                ax = 0.50f;
                ay = 0.50f;
            } else {
                float[] yAnchors = {0.22f, 0.36f, 0.50f, 0.30f, 0.44f};
                float[] xAnchors = {0.50f, 0.38f, 0.62f, 0.45f, 0.55f};
                ax = xAnchors[Math.abs(epIndex) % xAnchors.length];
                ay = yAnchors[Math.abs(epIndex) % yAnchors.length];
            }
            float dx = (vw - dw * scale) * ax;
            float dy = (vh - dh * scale) * ay;
            cropMatrix.setScale(scale, scale);
            cropMatrix.postTranslate(dx, dy);
            setImageMatrix(cropMatrix);
        }
    }

    private static boolean isDetailSessionActive(
            MainActivity a,
            DetailPostureHost host,
            int initialTicket,
            MainActivity.Screen initialScreen) {
        if (a == null || a.isFinishing()) return false;
        if (host != null
                && sActiveHost.get() == host
                && host.generation == a.generation
                && a.current != null
                && a.current.mobileDetail) {
            return true;
        }
        return initialTicket == a.generation && a.current == initialScreen;
    }

    static void show(MainActivity a, Cms.Site s, Cms.Video listing, Cms.Video ready) {
        if (a.redirectListing(s, listing)) return;
        normalizeVideoLinesEpisodeOrder(listing);
        if (ready != null && ready != listing) {
            normalizeVideoLinesEpisodeOrder(ready);
        }

        a.clearPlaybackLoading();
        a.cancelArtwork();
        a.cancelPageRequests();
        if (a.current != null) a.current.home = false;
        activeDetailSiteKey = (s != null && s.key != null) ? s.key : "";
        markMobileDetailScreen(a);
        if (s == null
                || (!SourceController.isConfigOrNetdiskSite(s)
                        && !ConfigCenterBridge.isConfigCenterSite(s))) {
            PluginDialogStyler.clearInteractivePluginUiLeaseIfNoVisibleDialog(a);
        }
        a.stopWeb();
        a.stopMagnet();
        a.releasePlayer();
        a.generation++;

        // Edge-to-edge transparent status bar with crisp white icons over the dark poster hero
        a.applyMobileSystemBars(false, true);
        SourceController.prewarmEngineAsync(a, s);

        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobilePostureLayout.Spec initSpec = computeDetailPostureSpec(a);
        final int topPad = getStatusBarHeight(a);
        final int screenH =
                a.windowHeight() > 0
                        ? a.windowHeight()
                        : a.getResources().getDisplayMetrics().heightPixels;
        final int foregroundHeroH =
                initSpec != null && initSpec.detailHeroHeightPx > 0
                        ? initSpec.detailHeroHeightPx
                        : Math.max(a.dp(390), Math.min(a.dp(556), Math.round(screenH * 0.61f)));
        final int posterWindowH = foregroundHeroH + a.dp(24);
        final int initAmbient = defaultAmbientForTitle(listing.title);
        final int minTouchPx =
                Math.max(a.dp(48), initSpec != null ? initSpec.minTouchTargetPx : a.dp(48));

        episodeLayoutPanelOpen = false;
        episodesSectionCollapsed = false;
        activeTmdbId = 0;
        activeTmdbIsTv = true;
        activeTmdbVideoKey = "";
        activeTmdbOriginalTitle = "";
        activeTmdbOriginalLang = "";
        activeTmdbOriginCountries = "";
        activeTmdbBackdropUrl = "";
        activeTmdbGenres = "";
        activeTmdbYear = "";
        activeTmdbOverview = "";
        activeTmdbCast = "";
        activeDoubanYear = "";
        activeDoubanCountries = "";
        activeDoubanGenres = "";
        activeDoubanCategory = "";
        activeDoubanId = WatchHistory.sanitizeDoubanId(listing.doubanId);
        activeDoubanVideoKey = activeDoubanId.isEmpty() ? "" : tmdbVideoKey(s, listing);
        if (activeRouteSession != null) {
            activeRouteSession.cancelAll();
            activeRouteSession = null;
        }
        activeTmdbEpisodes.clear();
        activeAiEpisodeTitles.clear();
        resetDetailSelectionState();
        activeVideoDescending = defaultEpisodeDescending();
        if (a.inlinePlayer != null) {
            a.inlinePlayer.detach();
            a.inlinePlayer = null;
        }

        a.root = new FrameLayout(a);
        a.root.setBackgroundColor(p.bgCanvas);
        a.watchRootLayout(a.root);
        if (!a.suppressTransitionContentView) {
            a.setContentView(a.root);
        }

        final MainActivity.Screen screen = a.current;
        final int ticket = a.generation;
        final Cms.Site[] activeSiteRef = {s};
        final Cms.Video[] activeVideoRef = {listing};
        final DetailPostureHost[] hostRef = {null};
        final boolean[] loadingDetached = {false};
        final ArtworkBinding artworkBinding = new ArtworkBinding();

        LinearLayout outerStack = a.vertical();
        InlineSlot inlineSlot = new InlineSlot(a);
        inlineSlot.setTag("detail-inline-slot");
        inlineSlot.setVisibility(View.GONE);

        FrameLayout stageFrame = new FrameLayout(a);

        // 1. Full-Screen Immersive Backdrop & Poster Layer
        final PortraitBackdropView backdropView =
                new PortraitBackdropView(a, posterWindowH, topPad + a.dp(54), initAmbient);
        backdropView.setTag("detail-backdrop");

        final MobileImmersiveBackdropView immersiveBackdrop = tryCreateImmersiveBackdrop(a);
        if (immersiveBackdrop != null) {
            immersiveBackdrop.setTag("detail-immersive-backdrop");
            immersiveBackdrop.addOnLayoutChangeListener(
                    (v, l, t, r, b, ol, ot, or, ob) -> {
                        if (hostRef[0] != null) hostRef[0].syncAmbientRightClearance();
                    });
        }

        final Runnable[] feedPortraitToImmersive = {null};
        final PosterHookImageView posterHook =
                new PosterHookImageView(
                        a,
                        backdropView,
                        () -> {
                            if (hostRef[0] != null) {
                                hostRef[0].syncCinemaBackdropSurfaces();
                            }
                            if (feedPortraitToImmersive[0] != null) {
                                feedPortraitToImmersive[0].run();
                            }
                        });
        posterHook.setTag("detail-cover");
        posterHook.setVisibility(View.GONE);
        final String[] resolvedPosterKey = {""};
        final String[] resolvedRatingKey = {""};
        final boolean[] lockedHomeHandoffArt = {false};

        // 2. Main Scrollable Foreground Content + Secondary Scroll for Two-Pane / Tabletop
        final ScrollView scrollView = new ScrollView(a);
        scrollView.setTag("detail-scroll");
        scrollView.setFillViewport(true);
        scrollView.setVerticalScrollBarEnabled(false);
        scrollView
                .getViewTreeObserver()
                .addOnScrollChangedListener(
                        () -> {
                            int sy = Math.max(0, scrollView.getScrollY());
                            backdropView.setScrollOffset(sy);
                            if (immersiveBackdrop != null) {
                                immersiveBackdrop.setCanvasColor(
                                        backdropView.currentEffectiveAtmosphereColor());
                                if (immersiveBackdrop.getParent() == stageFrame) {
                                    // HarmonyOS parity: background poster stays FIXED in place
                                    // (zero vertical scroll translation!) and smoothly veils into
                                    // bgCanvas as foreground content scrolls over it.
                                    immersiveBackdrop.setTranslationY(0f);
                                    float veil =
                                            computeBackdropScrollVeil(
                                                    sy,
                                                    Math.max(
                                                            1,
                                                            Math.round(
                                                                    backdropView.posterWindowHeight
                                                                            * 0.82f)));
                                    immersiveBackdrop.setAlpha(Math.max(0f, 1f - veil));
                                }
                            }
                        });
        a.scroll = scrollView;

        final ScrollView secondaryScrollView = new ScrollView(a);
        secondaryScrollView.setTag("detail-secondary-scroll");
        secondaryScrollView.setFillViewport(true);
        secondaryScrollView.setVerticalScrollBarEnabled(false);

        LinearLayout mainCol = a.vertical();

        // 2A. Foreground Hero Container (white typography over persistent dark poster scrim)
        FrameLayout heroStage = new FrameLayout(a);
        heroStage.setTag("detail-hero");

        LinearLayout heroCenterCol = a.vertical();
        heroCenterCol.setGravity(Gravity.CENTER_HORIZONTAL);
        heroCenterCol.setPadding(a.dp(20), 0, a.dp(20), a.dp(24));

        final MobileArtisticTitleView artisticTitleView = tryCreateArtisticTitleView(a);
        final String initialDisplayTitle =
                resolveDetailDisplayTitle(
                        listing.title,
                        ready != null ? ready.title : null,
                        MobileCuratedDiscovery.isCuratedSite(s));
        final TextView titleView = a.text(initialDisplayTitle, 26, Color.WHITE);
        titleView.setTypeface(null, Typeface.BOLD);
        titleView.setGravity(Gravity.CENTER);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setShadowLayer(a.dp(12), 0, a.dp(3), 0xB3000000);
        if (artisticTitleView != null) {
            artisticTitleView.setTag("detail-title");
            heroCenterCol.addView(artisticTitleView, new LinearLayout.LayoutParams(-2, -2));
            titleView.setVisibility(View.GONE);
        } else {
            titleView.setTag("detail-title");
            heroCenterCol.addView(titleView, new LinearLayout.LayoutParams(-1, -2));
        }

        // Ratings Row directly beneath Show Title (only configured/resolved badges shown)
        final HorizontalScrollView ratingScroll = new HorizontalScrollView(a);
        ratingScroll.setHorizontalScrollBarEnabled(false);
        ratingScroll.setVisibility(View.GONE);
        LinearLayout ratingRow = a.row();
        ratingRow.setGravity(Gravity.CENTER_VERTICAL);
        ratingScroll.addView(ratingRow);

        final LinearLayout ratingBadgesHost = a.row();
        ratingBadgesHost.setTag("detail-ratings-bar");
        ratingBadgesHost.setGravity(Gravity.CENTER_VERTICAL);
        ratingRow.addView(ratingBadgesHost, new LinearLayout.LayoutParams(-2, -2));

        LinearLayout.LayoutParams heroRatingLp = new LinearLayout.LayoutParams(-2, -2);
        heroRatingLp.topMargin = a.dp(8);
        heroRatingLp.gravity = Gravity.CENTER_HORIZONTAL;
        heroCenterCol.addView(ratingScroll, heroRatingLp);

        final LinearLayout pillsRow = a.vertical();
        pillsRow.setTag("detail-meta-pills");
        pillsRow.setGravity(Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams pillsRowLp = new LinearLayout.LayoutParams(-1, -2);
        pillsRowLp.topMargin = a.dp(10);
        heroCenterCol.addView(pillsRow, pillsRowLp);
        final int[] currentHeroEpCount = {0};
        final Runnable refreshHeroMeta =
                () -> {
                    if (a.isFinishing() || ticket != a.generation || a.current != screen) return;
                    populateHeroPills(a, pillsRow, activeVideoRef[0], currentHeroEpCount[0]);
                };

        heroCenterCol.addOnLayoutChangeListener(
                (v, l, t, r, b, ol, ot, or, ob) -> {
                    int titleTopY = heroStage.getTop() + t;
                    backdropView.setBlurStartY(titleTopY);
                });

        // 2B. Day/Night Adaptive Lower Sheet Surface (`bgCanvas`, rounded 24dp top corners)
        LinearLayout lowerBody = a.vertical();
        lowerBody.setTag("detail-lower-sheet");
        GradientDrawable lowerSheetBg = new GradientDrawable();
        lowerSheetBg.setColor(p.bgCanvas);
        float sheetR = a.dp(24);
        lowerSheetBg.setCornerRadii(new float[] {sheetR, sheetR, sheetR, sheetR, 0f, 0f, 0f, 0f});
        lowerBody.setBackground(lowerSheetBg);
        lowerBody.setPadding(a.dp(18), a.dp(18), a.dp(18), a.navigationBarHeight() + a.dp(40));

        // This title belongs to the poster overlay, outside the scrolling detail surface.
        TextView posterTitle = a.text(initialDisplayTitle, 23, Color.WHITE);
        posterTitle.setTag("detail-inline-title");
        posterTitle.setTypeface(null, Typeface.BOLD);
        posterTitle.setGravity(Gravity.CENTER);
        posterTitle.setMaxLines(3);
        posterTitle.setEllipsize(TextUtils.TruncateAt.END);

        final org.json.JSONObject[] binding = {null};
        final MobileRatingBadges.State ratingState = new MobileRatingBadges.State();
        final String[] mdblistLookupKey = {""};
        final Runnable[] enrichVerifiedRef = {null};
        final Runnable[] triggerMdblistRef = {null};
        final Runnable[] rerenderRatingsRef = {null};

        final Runnable onOpenTmdbApi =
                () ->
                        MobileSettingsScreen.openTmdbPersonalApiFromDetail(
                                a,
                                () -> {
                                    if (a.isFinishing()
                                            || ticket != a.generation
                                            || a.current != screen) return;
                                    mdblistLookupKey[0] = "";
                                    if (rerenderRatingsRef[0] != null) rerenderRatingsRef[0].run();
                                    if (enrichVerifiedRef[0] != null) enrichVerifiedRef[0].run();
                                });
        final Runnable onOpenMdblistApi =
                () ->
                        MobileRatingBadges.showMdblistApiSheet(
                                a,
                                () -> {
                                    if (a.isFinishing()
                                            || ticket != a.generation
                                            || a.current != screen) return;
                                    mdblistLookupKey[0] = "";
                                    if (rerenderRatingsRef[0] != null) rerenderRatingsRef[0].run();
                                    if (triggerMdblistRef[0] != null) triggerMdblistRef[0].run();
                                });
        final Runnable onRatingPrefsChanged =
                () -> {
                    if (a.isFinishing() || ticket != a.generation || a.current != screen) return;
                    if (rerenderRatingsRef[0] != null) rerenderRatingsRef[0].run();
                    if (triggerMdblistRef[0] != null) triggerMdblistRef[0].run();
                };
        rerenderRatingsRef[0] =
                () -> {
                    if (a.isFinishing() || ticket != a.generation || a.current != screen) return;
                    boolean overDarkHero =
                            hostRef[0] == null || hostRef[0].lastHeroDarkBackdrop || p.isDark;
                    MobileRatingBadges.renderDetailBar(
                            a,
                            ratingBadgesHost,
                            activeVideoRef[0],
                            ratingState,
                            onOpenTmdbApi,
                            onOpenMdblistApi,
                            onRatingPrefsChanged,
                            overDarkHero);
                    ratingScroll.setVisibility(
                            ratingBadgesHost.getChildCount() > 0 ? View.VISIBLE : View.GONE);
                };

        final Runnable rebindArtworkAndLogo =
                () -> {
                    if (a.isFinishing() || ticket != a.generation || a.current != screen) return;
                    Cms.Video curV = activeVideoRef[0];
                    if (curV == null) return;
                    DetailPostureHost h = hostRef[0];
                    MobilePostureLayout.Spec curSpec =
                            h != null && h.activeSpec != null ? h.activeSpec : initSpec;
                    int titleMaxW =
                            h != null && h.lastTitleMaxWidthPx > 0
                                    ? h.lastTitleMaxWidthPx
                                    : (curSpec != null
                                            ? curSpec.detailHeroTitleMaxWidthPx
                                            : a.dp(280));
                    int titleMaxH =
                            curSpec != null && curSpec.detailHeroTitleMaxHeightPx > 0
                                    ? curSpec.detailHeroTitleMaxHeightPx
                                    : a.dp(80);
                    String mediaType = resolveDetailMediaType(curV);
                    String scrapedWork =
                            binding[0] == null ? "" : safeTrim(binding[0].optString("title", ""));
                    String displayWork = scrapedWork.isEmpty() ? safeTrim(curV.title) : scrapedWork;
                    String displayPoster =
                            binding[0] == null
                                    ? safeTrim(curV.poster)
                                    : binding[0].optString("poster", safeTrim(curV.poster));
                    String yearStr =
                            !activeTmdbYear.isEmpty()
                                    ? activeTmdbYear
                                    : (!isPlaceholderMeta(curV.year)
                                            ? safeTrim(curV.year)
                                            : activeDoubanYear);
                    String areaStr =
                            !activeTmdbOriginCountries.isEmpty()
                                    ? activeTmdbOriginCountries
                                    : (!isPlaceholderMeta(curV.area)
                                            ? safeTrim(curV.area)
                                            : activeDoubanCountries);
                    String doubanIdHint = activeDoubanIdForVideo(activeSiteRef[0], curV);
                    String genreHint =
                            (!activeTmdbGenres.isEmpty() ? activeTmdbGenres + " " : "")
                                    + safeTrim(curV.genre)
                                    + " "
                                    + safeTrim(curV.remarks);
                    final boolean isQaFixture =
                            (curV.poster != null && curV.poster.startsWith("fixture://"))
                                    || (activeSiteRef[0] != null
                                            && "qa_fixture".equals(activeSiteRef[0].key));
                    final boolean curScrapeDisabled =
                            MobileSeriesScrape.isScrapeDisabled(a, activeSiteRef[0], curV);
                    final boolean effectivePrivateArt =
                            a.privateMode || isQaFixture || curScrapeDisabled;
                    InlineDetailSheet activeInlineSheet =
                            (h != null && h.inlineSheetRef != null) ? h.inlineSheetRef[0] : null;
                    if (artisticTitleView != null || activeInlineSheet != null) {
                        MobileClearLogoResolver.LogoRequest logoReq =
                                new MobileClearLogoResolver.LogoRequest(
                                        activeTmdbId,
                                        mediaType,
                                        displayWork,
                                        activeTmdbOriginalTitle,
                                        yearStr,
                                        preferredLanguageForDetail(a),
                                        areaStr,
                                        "",
                                        doubanIdHint,
                                        effectivePrivateArt,
                                        titleMaxW,
                                        titleMaxH);
                        if (artisticTitleView != null) {
                            artisticTitleView.bindWork(a, logoReq, displayWork, genreHint);
                        }
                        if (activeInlineSheet != null) {
                            activeInlineSheet.bindArtisticTitle(a, logoReq, displayWork, genreHint);
                        }
                    }
                    if (immersiveBackdrop != null
                            && (!lockedHomeHandoffArt[0] || binding[0] != null)) {
                        int slotW =
                                h != null && h.lastHeroStageWidthPx > 0
                                        ? h.lastHeroStageWidthPx
                                        : (curSpec != null
                                                ? curSpec.windowWidthPx
                                                : a.windowWidth());
                        int slotH =
                                h != null && h.lastHeroStageHeightPx > 0
                                        ? h.lastHeroStageHeightPx
                                        : (curSpec != null && curSpec.detailHeroHeightPx > 0
                                                ? curSpec.detailHeroHeightPx
                                                : foregroundHeroH);
                        final boolean preferLand =
                                MobileHeroArtworkResolver.shouldPreferLandscapeForSlot(
                                        curSpec != null && curSpec.detailHeroPreferLandscapeArt,
                                        slotW,
                                        slotH);
                        final long artGen = immersiveBackdrop.nextBindGeneration();
                        artworkBinding.begin(artGen, preferLand);
                        final boolean isFixture = isQaFixture;
                        if (!preferLand && !isFixture && feedPortraitToImmersive[0] != null) {
                            feedPortraitToImmersive[0].run();
                        }
                        if (isFixture
                                || preferLand
                                || !activeTmdbBackdropUrl.isEmpty()
                                || isHttpUrl(displayPoster)
                                || !displayWork.isEmpty()) {
                            MobileHeroArtworkResolver.HeroArtRequest artReq =
                                    new MobileHeroArtworkResolver.HeroArtRequest(
                                            activeTmdbId,
                                            mediaType,
                                            displayWork,
                                            yearStr,
                                            displayPoster,
                                            activeTmdbBackdropUrl,
                                            preferLand,
                                            effectivePrivateArt,
                                            slotW,
                                            slotH);
                            MobileHeroArtworkResolver.resolveAsync(
                                    a,
                                    artReq,
                                    art -> {
                                        if (a.isFinishing()
                                                || ticket != a.generation
                                                || a.current != screen) {
                                            return;
                                        }
                                        if (art == null || !art.isValid()) return;
                                        boolean isPureTextless =
                                                MobileHeroArtworkResolver.isPureTextlessSourceTag(
                                                        art.sourceTag);
                                        boolean isVerifiedTmdbArt =
                                                isPureTextless
                                                        || "tmdb_portrait".equals(art.sourceTag)
                                                        || "tmdb_portrait_fallback"
                                                                .equals(art.sourceTag)
                                                        || "tmdb_backdrop".equals(art.sourceTag);
                                        boolean acceptable =
                                                immersiveBackdrop.canAcceptArtwork(
                                                                artGen,
                                                                art.bitmap,
                                                                art.isLandscape,
                                                                preferLand,
                                                                slotW,
                                                                isPureTextless)
                                                        || (isVerifiedTmdbArt
                                                                && art.bitmap.getWidth() >= 480
                                                                && art.bitmap.getHeight() >= 420);
                                        if (!acceptable
                                                || !artworkBinding.accept(artGen, art.isLandscape))
                                            return;
                                        DetailPostureHost liveH = hostRef[0];
                                        MobilePostureLayout.Spec liveS =
                                                liveH != null && liveH.activeSpec != null
                                                        ? liveH.activeSpec
                                                        : curSpec;
                                        boolean reduced =
                                                MobileMotion.isReduced(a)
                                                        || (safeWindowTracker(a) != null
                                                                && safeWindowTracker(a)
                                                                        .currentSnapshot()
                                                                        .reducedMotion);
                                        int dispMode;
                                        int scrimMode;
                                        if (liveS != null && liveS.detailIsTabletop) {
                                            dispMode =
                                                    MobileImmersiveBackdropView
                                                            .MODE_TABLETOP_TOP_MEDIA;
                                            scrimMode = MobileImmersiveBackdropView.SCRIM_NONE;
                                        } else if (liveS != null && liveS.detailIsTwoPane) {
                                            dispMode =
                                                    art.isLandscape
                                                            ? MobileImmersiveBackdropView
                                                                    .MODE_WIDE_LANDSCAPE_16_9
                                                            : MobileImmersiveBackdropView
                                                                    .MODE_FULL_BLEED_PORTRAIT;
                                            if (liveS.detailHeroPreferLandscapeArt
                                                    && !art.isLandscape) {
                                                dispMode =
                                                        MobileImmersiveBackdropView
                                                                .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                                            }
                                            scrimMode =
                                                    MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER;
                                        } else if (liveS != null
                                                && liveS.detailHeroPreferLandscapeArt) {
                                            dispMode =
                                                    art.isLandscape
                                                            ? MobileImmersiveBackdropView
                                                                    .MODE_WIDE_LANDSCAPE_16_9
                                                            : MobileImmersiveBackdropView
                                                                    .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                                            scrimMode =
                                                    MobileImmersiveBackdropView
                                                            .SCRIM_LEFT_NARRATIVE;
                                        } else {
                                            dispMode =
                                                    MobileImmersiveBackdropView
                                                            .MODE_FULL_BLEED_PORTRAIT;
                                            if (liveS.detailHeroPreferLandscapeArt
                                                    && !art.isLandscape) {
                                                dispMode =
                                                        MobileImmersiveBackdropView
                                                                .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                                            }
                                            scrimMode =
                                                    MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER;
                                        }
                                        backdropView.setLowerEdgeSeedColor(art.bottomEdgeColor);
                                        if (liveH != null) {
                                            liveH.syncCinemaBackdropSurfaces();
                                        }
                                        int liveDetailAtmo =
                                                backdropView.currentEffectiveAtmosphereColor();
                                        immersiveBackdrop.configureAppearance(
                                                dispMode,
                                                scrimMode,
                                                p.isDark,
                                                liveDetailAtmo,
                                                reduced);
                                        immersiveBackdrop.setArtwork(
                                                artGen,
                                                art.bitmap,
                                                art.isLandscape,
                                                art.dominantColor,
                                                art.secondaryColor,
                                                art.bottomEdgeColor,
                                                art.highKeyFactor);
                                        if (liveH != null) liveH.syncAmbientRightClearance();
                                        if (backdropView.getPosterBitmap() == null
                                                || isVerifiedTmdbArt
                                                || backdropView.getVisibility() == View.VISIBLE) {
                                            posterHook.applyPosterBitmap(
                                                    art.bitmap, true, isPureTextless);
                                            refreshEpisodeStillBitmaps(a.root, art.bitmap);
                                        }
                                    });
                        } else if (feedPortraitToImmersive[0] != null) {
                            feedPortraitToImmersive[0].run();
                        }
                    }
                };

        feedPortraitToImmersive[0] =
                () -> {
                    if (immersiveBackdrop == null
                            || a.isFinishing()
                            || ticket != a.generation
                            || a.current != screen) {
                        return;
                    }
                    Bitmap bmp = backdropView.getPosterBitmap();
                    if (bmp == null || bmp.isRecycled()) return;
                    DetailPostureHost liveH = hostRef[0];
                    MobilePostureLayout.Spec liveS =
                            liveH != null && liveH.activeSpec != null ? liveH.activeSpec : initSpec;
                    int slotW =
                            liveH != null && liveH.lastHeroStageWidthPx > 0
                                    ? liveH.lastHeroStageWidthPx
                                    : (liveS != null ? liveS.windowWidthPx : a.windowWidth());
                    int slotH =
                            liveH != null && liveH.lastHeroStageHeightPx > 0
                                    ? liveH.lastHeroStageHeightPx
                                    : (liveS != null && liveS.detailHeroHeightPx > 0
                                            ? liveS.detailHeroHeightPx
                                            : foregroundHeroH);
                    boolean preferLand =
                            MobileHeroArtworkResolver.shouldPreferLandscapeForSlot(
                                    liveS != null && liveS.detailHeroPreferLandscapeArt,
                                    slotW,
                                    slotH);
                    long artGen = artworkBinding.previewGeneration();
                    if (preferLand && artGen < 0) return;
                    boolean isLand = bmp.getWidth() > bmp.getHeight() * 1.15f;
                    if (!immersiveBackdrop.canAcceptArtwork(
                            artGen, bmp, isLand, preferLand, slotW)) {
                        return;
                    }
                    int amb = backdropView.getAmbientColor();
                    boolean reduced =
                            MobileMotion.isReduced(a)
                                    || (safeWindowTracker(a) != null
                                            && safeWindowTracker(a)
                                                    .currentSnapshot()
                                                    .reducedMotion);
                    int dispMode;
                    int scrimMode;
                    if (liveS != null && liveS.detailIsTabletop) {
                        dispMode = MobileImmersiveBackdropView.MODE_TABLETOP_TOP_MEDIA;
                        scrimMode = MobileImmersiveBackdropView.SCRIM_NONE;
                    } else if (liveS != null && liveS.detailIsTwoPane) {
                        dispMode =
                                !preferLand
                                        ? MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT
                                        : (isLand
                                                ? MobileImmersiveBackdropView
                                                        .MODE_WIDE_LANDSCAPE_16_9
                                                : MobileImmersiveBackdropView
                                                        .MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION);
                        scrimMode = MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER;
                    } else if (preferLand && !isLand) {
                        dispMode = MobileImmersiveBackdropView.MODE_WIDE_PORTRAIT_AMBIENT_EXTENSION;
                        scrimMode = MobileImmersiveBackdropView.SCRIM_LEFT_NARRATIVE;
                    } else {
                        dispMode =
                                isLand
                                        ? MobileImmersiveBackdropView.MODE_WIDE_LANDSCAPE_16_9
                                        : MobileImmersiveBackdropView.MODE_FULL_BLEED_PORTRAIT;
                        scrimMode =
                                liveS != null && !liveS.detailHeroTitleCentered
                                        ? MobileImmersiveBackdropView.SCRIM_LEFT_NARRATIVE
                                        : MobileImmersiveBackdropView.SCRIM_BOTTOM_CENTER;
                    }
                    int liveDetailAtmo = backdropView.currentEffectiveAtmosphereColor();
                    immersiveBackdrop.configureAppearance(
                            dispMode, scrimMode, p.isDark, liveDetailAtmo, reduced);
                    immersiveBackdrop.setArtwork(
                            artGen, bmp, isLand, amb, amb, backdropView.lowerEdgeColor, 0.25f);
                    if (liveH != null) liveH.syncAmbientRightClearance();
                };

        final boolean isOfflineQaFixture =
                (s != null && "qa_fixture".equals(s.key))
                        || (listing.poster != null && listing.poster.startsWith("fixture://"));
        final Runnable[] refreshSynopsisFromTmdb = {null};
        final Runnable triggerMdblistLookup =
                () -> {
                    if (isOfflineQaFixture
                            || a.privateMode
                            || a.isFinishing()
                            || ticket != a.generation
                            || a.current != screen) {
                        return;
                    }
                    if (!TrackingRatingService.hasMdblistKey(a)) return;
                    if (!MobileRatingBadges.isMdblistEnabled(a)
                            && !MobileRatingBadges.isRtEnabled(a)
                            && !MobileRatingBadges.isTmdbEnabled(a)) {
                        return;
                    }
                    final Cms.Video target = activeVideoRef[0];
                    if (target == null) return;
                    final int tmdbIdSnap = activeTmdbId;
                    final boolean isTvSnap =
                            tmdbIdSnap > 0
                                    ? activeTmdbIsTv
                                    : !"movie".equals(resolveDetailMediaType(target));
                    final String yearSnap =
                            !activeTmdbYear.isEmpty() ? activeTmdbYear : safeTrim(target.year);
                    final String origSnap = activeTmdbOriginalTitle;
                    final String mKey =
                            tmdbIdSnap
                                    + "|"
                                    + isTvSnap
                                    + "|"
                                    + safeTrim(target.title)
                                    + "|"
                                    + origSnap
                                    + "|"
                                    + yearSnap;
                    if (mKey.equals(mdblistLookupKey[0])) return;
                    mdblistLookupKey[0] = mKey;
                    TrackingRatingService.lookupMdblistAsync(
                            a,
                            target.title,
                            origSnap,
                            yearSnap,
                            tmdbIdSnap,
                            isTvSnap,
                            mr -> {
                                if (mr == null
                                        || a.isFinishing()
                                        || ticket != a.generation
                                        || a.current != screen
                                        || target != activeVideoRef[0]) {
                                    return;
                                }
                                if (mr.mdblistScore > 0) {
                                    ratingState.mdblistScore = mr.mdblistScore;
                                }
                                if (mr.rottenTomatoes > 0) {
                                    ratingState.rtPercent = mr.rottenTomatoes;
                                }
                                if (mr.rtAudience > 0) ratingState.rtAudience = mr.rtAudience;
                                if (mr.metacritic > 0) ratingState.metacritic = mr.metacritic;
                                if (mr.imdb > 0) ratingState.imdbScore = mr.imdb;
                                if (mr.trakt > 0) ratingState.traktScore = mr.trakt;
                                if (mr.tmdb > 0 && ratingState.tmdbScore <= 0) {
                                    ratingState.tmdbScore = mr.tmdb;
                                }
                                ratingState.mdblistSettled = true;
                                rerenderRatingsRef[0].run();
                            });
                };
        triggerMdblistRef[0] = triggerMdblistLookup;

        final Runnable[] onCanonicalIdentityResolvedRef = {null};
        final String[] autoEpisodeScrapeKey = {""};
        final Runnable enrichVerified =
                () -> {
                    final Cms.Video target = activeVideoRef[0];
                    if (MobileSeriesScrape.isScrapeDisabled(a, activeSiteRef[0], target)) {
                        return;
                    }
                    final org.json.JSONObject activeBindingSnapshot = binding[0];
                    final Runnable triggerKeylessAutoEpisodes =
                            () -> {
                                if (a.isFinishing()
                                        || a.isDestroyed()
                                        || a.privateMode
                                        || isOfflineQaFixture
                                        || ticket != a.generation
                                        || a.current != screen
                                        || target != activeVideoRef[0]
                                        || target == null
                                        || MobileSeriesScrape.isScrapeDisabled(
                                                a, activeSiteRef[0], target)) {
                                    return;
                                }
                                if (binding[0] != null || !activeTmdbEpisodes.isEmpty()) return;
                                String scrapeKey =
                                        (target.id == null ? "" : target.id)
                                                + "|"
                                                + (target.title == null ? "" : target.title);
                                if (scrapeKey.equals(autoEpisodeScrapeKey[0])) return;
                                autoEpisodeScrapeKey[0] = scrapeKey;
                                MobileScrapeDialog.autoScrapeEpisodesKeylessAsync(
                                        a,
                                        target,
                                        eps -> {
                                            if (a.isFinishing()
                                                    || a.isDestroyed()
                                                    || a.privateMode
                                                    || ticket != a.generation
                                                    || a.current != screen
                                                    || binding[0] != activeBindingSnapshot
                                                    || target != activeVideoRef[0]
                                                    || eps == null
                                                    || eps.isEmpty()) {
                                                return;
                                            }
                                            for (java.util.Map.Entry<
                                                            Integer, TmdbService.EpisodeStill>
                                                    e : eps.entrySet()) {
                                                if (!activeTmdbEpisodes.containsKey(e.getKey())) {
                                                    activeTmdbEpisodes.put(
                                                            e.getKey(), e.getValue());
                                                }
                                            }
                                            refreshEpisodeTmdbStills(
                                                    a,
                                                    a.root,
                                                    target.title,
                                                    activeTmdbEpisodes,
                                                    binding[0]);
                                        });
                            };
                    if (TmdbService.isConfigured(a)) {
                        if (!isOfflineQaFixture) {
                            a.ui.postDelayed(
                                    () -> {
                                        if (a.isFinishing()
                                                || a.isDestroyed()
                                                || ticket != a.generation
                                                || a.current != screen
                                                || binding[0] != activeBindingSnapshot
                                                || target != activeVideoRef[0]
                                                || MobileSeriesScrape.isScrapeDisabled(
                                                        a, activeSiteRef[0], target)) {
                                            return;
                                        }
                                        TmdbService.Callback<TmdbService.EnrichedMeta> onMeta =
                                                meta -> {
                                                    if (a.isFinishing()
                                                            || ticket != a.generation
                                                            || a.current != screen
                                                            || binding[0] != activeBindingSnapshot
                                                            || target != activeVideoRef[0]
                                                            || MobileSeriesScrape.isScrapeDisabled(
                                                                    a, activeSiteRef[0], target)) {
                                                        return;
                                                    }
                                                    if (meta == null) {
                                                        ratingState.tmdbSettled = true;
                                                        rerenderRatingsRef[0].run();
                                                        triggerMdblistLookup.run();
                                                        triggerKeylessAutoEpisodes.run();
                                                        return;
                                                    }
                                                    activeTmdbId = meta.tmdbId;
                                                    activeTmdbIsTv = meta.isTv;
                                                    activeTmdbVideoKey =
                                                            tmdbVideoKey(activeSiteRef[0], target);
                                                    activeTmdbOriginalTitle =
                                                            safeTrim(meta.originalTitle);
                                                    activeTmdbOriginalLang =
                                                            safeTrim(meta.originalLanguage);
                                                    activeTmdbOriginCountries =
                                                            meta.originCountries != null
                                                                            && !meta.originCountries
                                                                                    .isEmpty()
                                                                    ? TextUtils.join(
                                                                            ",",
                                                                            meta.originCountries)
                                                                    : "";
                                                    activeTmdbBackdropUrl =
                                                            safeTrim(meta.backdropUrl);
                                                    activeTmdbGenres = safeTrim(meta.genres);
                                                    activeTmdbYear = safeTrim(meta.releaseYear);
                                                    activeTmdbOverview = safeTrim(meta.overview);
                                                    activeTmdbCast = safeTrim(meta.castLine);
                                                    activeTmdbCastCredits.clear();
                                                    activeTmdbCastCredits.addAll(meta.castCredits);
                                                    activeTmdbEpisodes.putAll(meta.episodes);
                                                    ratingState.tmdbMeta = meta;
                                                    if (meta.voteAverage > 0) {
                                                        ratingState.tmdbScore = meta.voteAverage;
                                                    }
                                                    ratingState.tmdbSettled = true;
                                                    rerenderRatingsRef[0].run();
                                                    triggerMdblistLookup.run();
                                                    rebindArtworkAndLogo.run();
                                                    refreshEpisodeTmdbStills(
                                                            a,
                                                            a.root,
                                                            target.title,
                                                            activeTmdbEpisodes,
                                                            binding[0]);
                                                    if (meta.episodes.isEmpty()) {
                                                        triggerKeylessAutoEpisodes.run();
                                                    }
                                                    if (refreshSynopsisFromTmdb[0] != null) {
                                                        refreshSynopsisFromTmdb[0].run();
                                                    }
                                                    refreshHeroMeta.run();
                                                    backfillCanonicalIdentity(
                                                            a,
                                                            activeSiteRef[0],
                                                            target,
                                                            WatchHistory.formatTmdbKey(
                                                                    activeTmdbId, activeTmdbIsTv),
                                                            activeDoubanIdForVideo(
                                                                    activeSiteRef[0], target),
                                                            activeTmdbYear);
                                                    if (onCanonicalIdentityResolvedRef[0] != null) {
                                                        onCanonicalIdentityResolvedRef[0].run();
                                                    }
                                                };
                                        if (activeBindingSnapshot != null) {
                                            TmdbService.enrichDetailByBindingAsync(
                                                    a, activeBindingSnapshot, target, onMeta);
                                        } else {
                                            TmdbService.enrichDetailAsync(a, target, onMeta);
                                        }
                                    },
                                    240L);
                        }
                    } else if (!isOfflineQaFixture) {
                        a.ui.postDelayed(
                                () -> {
                                    triggerMdblistLookup.run();
                                    triggerKeylessAutoEpisodes.run();
                                },
                                260L);
                    }
                };
        enrichVerifiedRef[0] = enrichVerified;
        rerenderRatingsRef[0].run();

        if (!isOfflineQaFixture && !a.privateMode) {
            a.ui.postDelayed(
                    () -> {
                        if (a.isFinishing()
                                || a.isDestroyed()
                                || ticket != a.generation
                                || a.current != screen) {
                            return;
                        }
                        String rKey =
                                (listing.title == null ? "" : listing.title)
                                        + "|"
                                        + (listing.year == null ? "" : listing.year);
                        if (!rKey.equals(resolvedRatingKey[0])) {
                            resolvedRatingKey[0] = rKey;
                            ImmersivePoster.resolveMediaRatings(
                                    a,
                                    listing,
                                    ratings -> {
                                        if (a.isFinishing()
                                                || ticket != a.generation
                                                || a.current != screen) return;
                                        if (ratings.douban >= 2.0) {
                                            ratingState.doubanScore = ratings.douban;
                                        }
                                        if (ratings.rtPercent >= 1 && ratingState.rtPercent <= 0) {
                                            ratingState.rtPercent = ratings.rtPercent;
                                        }
                                        if (ratings.hasMetadata()) {
                                            if (!ratings.doubanId.isEmpty()) {
                                                activeDoubanId = ratings.doubanId;
                                                activeDoubanVideoKey =
                                                        tmdbVideoKey(
                                                                activeSiteRef[0],
                                                                activeVideoRef[0]);
                                            }
                                            if (!ratings.year.isEmpty()) {
                                                activeDoubanYear = ratings.year;
                                            }
                                            if (!ratings.countries.isEmpty()) {
                                                activeDoubanCountries = ratings.countries;
                                            }
                                            if (!ratings.genres.isEmpty()) {
                                                activeDoubanGenres = ratings.genres;
                                            }
                                            if (!ratings.category.isEmpty()) {
                                                activeDoubanCategory = ratings.category;
                                            }
                                            refreshHeroMeta.run();
                                            if (!ratings.doubanId.isEmpty()) {
                                                backfillCanonicalIdentity(
                                                        a,
                                                        activeSiteRef[0],
                                                        activeVideoRef[0],
                                                        activeTmdbKeyForVideo(
                                                                activeSiteRef[0],
                                                                activeVideoRef[0]),
                                                        ratings.doubanId,
                                                        ratings.year);
                                                if (onCanonicalIdentityResolvedRef[0] != null) {
                                                    onCanonicalIdentityResolvedRef[0].run();
                                                }
                                            }
                                        }
                                        ratingState.doubanSettled = true;
                                        rerenderRatingsRef[0].run();
                                        if (ratings.hasMetadata()) {
                                            rebindArtworkAndLogo.run();
                                        }
                                    });
                        }
                    },
                    260L);
        }

        final LinearLayout playBtnWrap = a.vertical();

        final LinearLayout synopsisWrap = a.vertical();
        disableClippingCompat(synopsisWrap);

        final TextView loadingState =
                a.text(
                        MobileCuratedDiscovery.isCuratedSite(s)
                                ? "正在您已添加的订阅源中匹配播放资源…"
                                : "正在加载剧集资源…",
                        13.5f,
                        DETAIL_INK_SECONDARY);
        loadingState.setTag("detail-loading");
        loadingState.setGravity(Gravity.CENTER);
        loadingState.setPadding(a.dp(4), a.dp(24), a.dp(4), a.dp(16));

        final LinearLayout detailsBody = a.vertical();
        disableClippingCompat(detailsBody);

        final int[] beforeInlineScroll = {0};
        final InlineDetailSheet[] inlineSheet = {null};
        inlineSlot.onDisplayChanged =
                () -> {
                    if (hostRef[0] != null) {
                        hostRef[0].syncInlineDisplayState();
                    }
                };

        // 3. Floating Top Navigation Bar in HarmonyOS Smoked Cinema Glass Style
        // (_OhosDetailGlassButton)
        //    Left: Circular Smoked-Glass Back button
        //    Right: Netdisk QR Scan circle + Favorite stadium capsule (zero duplicate换源 button!)
        final int topGlassInk = 0xFFF8FAFC;
        final float glassElevPx = 0f;

        LinearLayout topNavRow = a.row();
        topNavRow.setTag("detail-top-nav");
        topNavRow.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout backBtn = new FrameLayout(a);
        backBtn.setTag("detail-back");
        backBtn.setContentDescription("返回");
        backBtn.setBackground(
                MobileTheme.insetControl(
                        a, MobileTheme.ohosDetailTopGlassBg(a, 999f, false), 2, 2));
        UiCompat.setElevation(backBtn, glassElevPx);
        backBtn.setMinimumWidth(minTouchPx);
        backBtn.setMinimumHeight(minTouchPx);
        MobileIcons.IconView backIcon =
                MobileIcons.create(a, MobileIcons.IC_BACK, 19f, topGlassInk);
        backIcon.setStrokeWidthUnits(2.2f);
        backBtn.addView(backIcon, new FrameLayout.LayoutParams(a.dp(19), a.dp(19), Gravity.CENTER));
        MobileMotion.bindTactilePress(backBtn, 0.96f);
        backBtn.setOnClickListener(v -> a.onBackPressed());
        topNavRow.addView(backBtn, new LinearLayout.LayoutParams(minTouchPx, minTouchPx));

        View topSpacer = new View(a);
        topNavRow.addView(topSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        // Detached status holders (live route controls now live inside the unified HarmonyOS Route
        // Deck below)
        final LinearLayout sourceTopPill = null;
        final TextView sourceTopBtn = a.text("", 12f, p.textPrimary);
        final MobileIcons.IconView srcDownIcon =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_DOWN, 11.5f, p.textSecondary);
        final Runnable[] openRoutePopoverRef = {null};

        // Top-right Tools Row: Icon-only circular Favorite button (hollow white heart -> solid red
        // heart)
        LinearLayout rightActionPill = a.row();
        rightActionPill.setGravity(Gravity.CENTER_VERTICAL);
        rightActionPill.setMinimumHeight(minTouchPx);
        topNavRow.addView(rightActionPill, new LinearLayout.LayoutParams(-2, minTouchPx));

        // Legacy My Cloud Drive top shortcut removed per Round 5 cleanup
        final FrameLayout downloadTopBtn = null;

        final FrameLayout favTopBtn = new FrameLayout(a);
        favTopBtn.setTag("detail-favorite");
        favTopBtn.setMinimumWidth(minTouchPx);
        favTopBtn.setMinimumHeight(minTouchPx);
        favTopBtn.setBackground(
                MobileTheme.insetControl(
                        a, MobileTheme.ohosDetailTopGlassBg(a, 999f, false), 2, 2));
        UiCompat.setElevation(favTopBtn, glassElevPx);
        final MobileIcons.IconView favIcon =
                MobileIcons.create(a, MobileIcons.IC_HEART, 19f, topGlassInk);
        favIcon.setStrokeWidthUnits(2.0f);
        favTopBtn.addView(
                favIcon, new FrameLayout.LayoutParams(a.dp(19), a.dp(19), Gravity.CENTER));
        MobileMotion.bindTactilePress(favTopBtn, 0.96f);
        rightActionPill.addView(favTopBtn, new LinearLayout.LayoutParams(minTouchPx, minTouchPx));

        final DetailPostureHost host =
                new DetailPostureHost(
                        a,
                        ticket,
                        a.root,
                        outerStack,
                        inlineSlot,
                        stageFrame,
                        backdropView,
                        immersiveBackdrop,
                        posterHook,
                        scrollView,
                        secondaryScrollView,
                        mainCol,
                        heroStage,
                        heroCenterCol,
                        artisticTitleView,
                        titleView,
                        pillsRow,
                        lowerBody,
                        ratingScroll,
                        playBtnWrap,
                        synopsisWrap,
                        loadingState,
                        detailsBody,
                        posterTitle,
                        topNavRow,
                        backBtn,
                        sourceTopPill,
                        rightActionPill,
                        downloadTopBtn,
                        favTopBtn,
                        inlineSheet,
                        beforeInlineScroll,
                        activeVideoRef,
                        activeSiteRef,
                        rebindArtworkAndLogo,
                        loadingDetached);
        hostRef[0] = host;
        sActiveHost = new java.lang.ref.WeakReference<>(host);
        host.applyPostureLayout(initSpec);

        // Consume exact resolved poster handoff from Home Hero/Card so Detail starts on Frame 0
        // with the exact same poster bitmap and keeps it locked against CMS / secondary poster
        // swaps unless the user explicitly binds a different work via manual scrape.
        final MobilePosterTransition.PosterHandoff posterHandoff =
                MobilePosterTransition.consumePendingHandoff(listing);
        boolean handoffAlreadyHd = false;
        if (posterHandoff != null
                && posterHandoff.bitmap != null
                && !posterHandoff.bitmap.isRecycled()) {
            Bitmap hb = posterHandoff.bitmap;
            handoffAlreadyHd =
                    (hb.getWidth() >= 480 && hb.getHeight() >= 680)
                            || (posterHandoff.isLandscape
                                    && hb.getWidth() >= 900
                                    && hb.getHeight() >= 500);
            if (handoffAlreadyHd && posterHandoff.fromImmersiveHero) {
                lockedHomeHandoffArt[0] = true;
            }
            backdropView.setLowerEdgeSeedColor(posterHandoff.bottomEdgeColor);
            host.syncCinemaBackdropSurfaces();
            posterHook.applyPosterBitmap(
                    hb, handoffAlreadyHd, handoffAlreadyHd && posterHandoff.fromImmersiveHero);
            if (immersiveBackdrop != null) {
                long handoffGen = immersiveBackdrop.nextBindGeneration();
                int liveAtmo = backdropView.currentEffectiveAtmosphereColor();
                immersiveBackdrop.setCanvasColor(liveAtmo);
                immersiveBackdrop.setArtwork(
                        handoffGen,
                        hb,
                        posterHandoff.isLandscape,
                        posterHandoff.dominantColor,
                        posterHandoff.secondaryColor,
                        posterHandoff.bottomEdgeColor,
                        posterHandoff.highKeyFactor);
            }
            if (handoffAlreadyHd) {
                resolvedPosterKey[0] =
                        (listing.title == null ? "" : listing.title)
                                + "|"
                                + (listing.poster == null ? "" : listing.poster);
            }
        }

        if (!handoffAlreadyHd
                && listing.poster != null
                && !listing.poster.isEmpty()
                && !listing.poster.startsWith("fixture://")) {
            a.poster(listing.poster, posterHook, true);
        }
        if (!handoffAlreadyHd
                && (listing.poster == null || !listing.poster.startsWith("fixture://"))) {
            // Defer secondary HD poster scraping briefly so primary detailContent gets uncontested
            // sockets
            a.ui.postDelayed(
                    () -> {
                        if (a.isFinishing()
                                || a.isDestroyed()
                                || ticket != a.generation
                                || a.current != screen) {
                            return;
                        }
                        String pKey =
                                (listing.title == null ? "" : listing.title)
                                        + "|"
                                        + (listing.poster == null ? "" : listing.poster);
                        if (!pKey.equals(resolvedPosterKey[0])) {
                            resolvedPosterKey[0] = pKey;
                            resolveHdPortraitPosterCompat(
                                    a,
                                    listing.title,
                                    listing.year,
                                    listing.actor,
                                    listing.director,
                                    listing.poster,
                                    !a.privateMode,
                                    hdBmp -> {
                                        posterHook.applyPosterBitmap(hdBmp, true);
                                        refreshEpisodeStillBitmaps(a.root, hdBmp);
                                    });
                        }
                    },
                    220L);
        }

        final Runnable syncFavStyle =
                () -> {
                    boolean faved =
                            Favorites.contains(
                                    a.prefs.getString(Prefs.FAVORITES, "[]"),
                                    activeSiteRef[0].key,
                                    activeVideoRef[0].id);
                    favIcon.setIcon(faved ? MobileIcons.IC_HEART_FILLED : MobileIcons.IC_HEART);
                    favIcon.setTint(faved ? 0xFFFF3B30 : topGlassInk);
                    favTopBtn.setContentDescription(faved ? "取消收藏" : "收藏");
                    favTopBtn.setBackground(
                            MobileTheme.insetControl(
                                    a, MobileTheme.ohosDetailTopGlassBg(a, 999f, faved), 2, 2));
                };
        syncFavStyle.run();
        favTopBtn.setOnClickListener(
                view -> {
                    final Cms.Site targetSite = activeSiteRef[0];
                    final Cms.Video targetVideo = activeVideoRef[0];
                    CloudSyncDialog.toggleFavoriteWithTombstone(
                            a,
                            targetSite.key,
                            targetVideo,
                            faved -> {
                                favIcon.setIcon(
                                        faved ? MobileIcons.IC_HEART_FILLED : MobileIcons.IC_HEART);
                                favIcon.setTint(faved ? 0xFFFF3B30 : topGlassInk);
                                favTopBtn.setContentDescription(faved ? "取消收藏" : "收藏");
                                favTopBtn.setBackground(
                                        MobileTheme.insetControl(
                                                a,
                                                MobileTheme.ohosDetailTopGlassBg(a, 999f, faved),
                                                2,
                                                2));
                                MobileMotion.popBounce(favIcon);
                                if (faved) {
                                    MobileFavoritePostcard.show(
                                            a,
                                            targetVideo.title,
                                            targetVideo.poster,
                                            MobileFavoritePostcard.peekBitmapFromView(posterHook));
                                } else {
                                    MobileFavoritePostcard.dismissActive();
                                    a.toast("已取消收藏");
                                }
                            });
                });

        final TvSearchContext recoverCtx =
                new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
        final boolean[] sameSiteHistoryRetried = {false};
        WatchHistory.Entry initBm = null;
        for (WatchHistory.Entry entry : a.watchHistory()) {
            if (entry != null
                    && WatchHistory.matchesSite(entry, s)
                    && Objects.equals(entry.id, listing.id)) {
                initBm = entry;
                break;
            }
        }
        if (a.historyFallbackBookmark != null
                && !sameHistoryTitle(a.historyFallbackBookmark.title, listing.title)
                && !(WatchHistory.matchesSite(a.historyFallbackBookmark, s)
                        && Objects.equals(a.historyFallbackBookmark.id, listing.id))) {
            a.historyFallbackBookmark = null;
        }
        initBm =
                CatalogScreen.preferNewerTvBookmark(
                        a.config == null ? null : a.config.sites,
                        s,
                        initBm,
                        a.historyFallbackBookmark);
        if (initBm == null && a.historyFallbackBookmark != null) {
            initBm = a.historyFallbackBookmark;
        }
        final WatchHistory.Entry openingBookmark = WatchHistory.cloneEntry(initBm);
        final Runnable[] trySameSiteRecoverRef = new Runnable[1];
        final int[] requestedSwitchLineIdx = {-1};
        final Cms.Line[] requestedSwitchLineRef = {null};
        final PrimaryPlayAction[] latestResolvedActionRef = {null};
        final MobileDetailRoutePicker.DetailRouteSession[] routeSessionRef = {null};
        final boolean[] bgMultiSourceStarted = {false};
        final boolean[] autoCrossSourceTriggered = {false};

        final Runnable syncSourceTopPillLabel =
                () -> {
                    if (!isDetailSessionActive(a, hostRef[0], ticket, screen)) return;
                    Cms.Site curS = activeSiteRef[0];
                    Cms.Video curV = activeVideoRef[0];
                    MobileDetailRoutePicker.DetailRouteSession rs =
                            activeRouteSession != null ? activeRouteSession : routeSessionRef[0];
                    int depotCnt = (rs != null && rs.depots != null) ? rs.depots.size() : 0;
                    int matchedSrcCount = rs == null ? 0 : rs.totalMatchedSourcesAllDepots();
                    String baseLabel;
                    if (curV != null
                            && curV.lines != null
                            && !curV.lines.isEmpty()
                            && activeDetailLineIndex >= 0
                            && activeDetailLineIndex < curV.lines.size()) {
                        baseLabel = curV.lines.get(activeDetailLineIndex).name;
                    } else if (curS != null && !MobileCuratedDiscovery.isCuratedSite(curS)) {
                        baseLabel = MobileDetailRoutePicker.cleanSiteDisplayName(curS.name);
                    } else {
                        baseLabel = rs != null && rs.isAnySearching() ? "匹配线路…" : "切换线路";
                    }
                    if (matchedSrcCount > 1) {
                        sourceTopBtn.setText(baseLabel + " · " + matchedSrcCount + "源");
                    } else {
                        sourceTopBtn.setText(baseLabel);
                    }
                    srcDownIcon.setVisibility(View.VISIBLE);
                    View deckDepotCap =
                            a.root == null
                                    ? null
                                    : a.root.findViewWithTag("detail-route-depot-caption");
                    if (deckDepotCap instanceof TextView) {
                        ((TextView) deckDepotCap)
                                .setText(depotCnt > 1 ? ("仓库 (" + depotCnt + ")") : "仓库");
                    }
                    View deckDepotLbl =
                            a.root == null
                                    ? null
                                    : a.root.findViewWithTag("detail-route-depot-lbl");
                    if (deckDepotLbl instanceof TextView && rs != null) {
                        MobileDetailRoutePicker.DepotState curDs = rs.stateFor(rs.activeDepotId());
                        if (curDs != null && curDs.option != null) {
                            ((TextView) deckDepotLbl).setText(curDs.option.name);
                        }
                    }
                    View deckSrcCap =
                            a.root == null
                                    ? null
                                    : a.root.findViewWithTag("detail-route-source-caption");
                    if (deckSrcCap instanceof TextView) {
                        ((TextView) deckSrcCap)
                                .setText(
                                        matchedSrcCount > 1
                                                ? ("片源 (" + matchedSrcCount + ")")
                                                : "片源");
                    }
                    View inlineSwitchLbl =
                            a.root == null
                                    ? null
                                    : a.root.findViewWithTag("detail-inline-switch-lbl");
                    if (inlineSwitchLbl instanceof TextView) {
                        if (curS != null && !MobileCuratedDiscovery.isCuratedSite(curS)) {
                            ((TextView) inlineSwitchLbl)
                                    .setText(
                                            MobileDetailRoutePicker.cleanSiteDisplayName(
                                                    curS.name));
                        }
                        inlineSwitchLbl.setContentDescription(
                                matchedSrcCount > 1 ? "切换片源，共" + matchedSrcCount + "个源" : "切换片源");
                    }
                    View deckLinePick =
                            a.root == null ? null : a.root.findViewWithTag("detail-source-picker");
                    if (deckLinePick instanceof TextView
                            && curV != null
                            && curV.lines != null
                            && !curV.lines.isEmpty()
                            && activeDetailLineIndex >= 0
                            && activeDetailLineIndex < curV.lines.size()) {
                        String ln = curV.lines.get(activeDetailLineIndex).name;
                        ((TextView) deckLinePick)
                                .setText((ln == null || ln.trim().isEmpty()) ? "默认线路" : ln.trim());
                    }
                };

        // Populate initial metadata pills from listing
        populateHeroPills(a, pillsRow, listing, 0);

        @SuppressWarnings("unchecked")
        final MainActivity.Done<Cms.Video>[] presentRef = new MainActivity.Done[1];
        MainActivity.Done<Cms.Video> present =
                v -> {
                    final Cms.Site curSite = activeSiteRef[0];
                    String listId = listing.id == null ? "" : listing.id.trim();
                    if (!Cms.Site.isGenericPlaceholderVodId(listId)
                            && (Cms.Site.isGenericPlaceholderVodId(v.id)
                                    || (Cms.Site.looksLikeNetdiskShareId(listId)
                                            && !Cms.Site.looksLikeNetdiskShareId(v.id)))) {
                        v.id = listId;
                    }
                    if (v.poster == null || v.poster.isEmpty()) v.poster = listing.poster;
                    if (isPlaceholderMeta(v.year) && !isPlaceholderMeta(listing.year)) {
                        v.year = listing.year;
                    }
                    if (isPlaceholderMeta(v.area) && !isPlaceholderMeta(listing.area)) {
                        v.area = listing.area;
                    }
                    if (isPlaceholderMeta(v.genre) && !isPlaceholderMeta(listing.genre)) {
                        v.genre = listing.genre;
                    }
                    if (isPlaceholderMeta(v.tag) && !isPlaceholderMeta(listing.tag)) {
                        v.tag = listing.tag;
                    }
                    boolean authoritativeListing =
                            MobileCuratedDiscovery.isCuratedSite(s)
                                    || (curSite != null
                                            && s != null
                                            && !Objects.equals(curSite.key, s.key));
                    v.title =
                            resolveDetailDisplayTitle(listing.title, v.title, authoritativeListing);
                    boolean badLiveDesc = looksLikeLivestreamMetaText(v.description);
                    if (badLiveDesc || v.description == null || v.description.trim().isEmpty()) {
                        String fallbackDesc =
                                listing.description != null
                                                && !listing.description.trim().isEmpty()
                                                && !looksLikeLivestreamMetaText(listing.description)
                                        ? listing.description
                                        : "";
                        if (badLiveDesc || !fallbackDesc.isEmpty()) {
                            v.description = fallbackDesc;
                        }
                    }
                    normalizeVideoLinesEpisodeOrder(v);
                    activeVideoRef[0] = v;
                    syncFavStyle.run();
                    final Runnable refreshBinding =
                            () -> {
                                if (!isDetailSessionActive(a, hostRef[0], ticket, screen)
                                        || v != activeVideoRef[0]) return;
                                binding[0] = MobileSeriesScrape.load(a, curSite, v);
                                ratingState.tmdbScore = 0.0;
                                ratingState.tmdbMeta = null;
                                ratingState.mdblistScore = 0;
                                ratingState.rtAudience = 0;
                                ratingState.metacritic = 0;
                                ratingState.imdbScore = 0.0;
                                ratingState.traktScore = 0.0;
                                ratingState.tmdbSettled = false;
                                ratingState.mdblistSettled = false;
                                mdblistLookupKey[0] = "";
                                rerenderRatingsRef[0].run();
                                episodeLayoutPanelOpen = false;
                                episodesSectionCollapsed = false;
                                activeTmdbId = 0;
                                activeTmdbVideoKey = tmdbVideoKey(curSite, v);
                                activeDoubanId = WatchHistory.sanitizeDoubanId(v.doubanId);
                                activeDoubanVideoKey =
                                        activeDoubanId.isEmpty() ? "" : tmdbVideoKey(curSite, v);
                                if (binding[0] != null) {
                                    String bp = binding[0].optString("provider", "");
                                    String bid = binding[0].optString("id", "").trim();
                                    String bkind = binding[0].optString("kind", "").trim();
                                    if ("tmdb".equalsIgnoreCase(bp) && bid.matches("[1-9][0-9]*")) {
                                        try {
                                            activeTmdbId = Integer.parseInt(bid);
                                            activeTmdbIsTv = !"movie".equalsIgnoreCase(bkind);
                                        } catch (NumberFormatException ignored) {
                                        }
                                    } else if ("douban".equalsIgnoreCase(bp)) {
                                        String sd = WatchHistory.sanitizeDoubanId(bid);
                                        if (!sd.isEmpty()) {
                                            activeDoubanId = sd;
                                            activeDoubanVideoKey = tmdbVideoKey(curSite, v);
                                        }
                                    }
                                    backfillCanonicalIdentity(
                                            a,
                                            curSite,
                                            v,
                                            activeTmdbKeyForVideo(curSite, v),
                                            activeDoubanIdForVideo(curSite, v),
                                            binding[0].optString("year", v.year));
                                }
                                activeTmdbEpisodes.clear();
                                autoEpisodeScrapeKey[0] = "";
                                activeTmdbOriginalTitle = "";
                                activeTmdbOriginalLang = "";
                                activeTmdbOriginCountries = "";
                                activeTmdbBackdropUrl =
                                        binding[0] == null
                                                ? ""
                                                : safeTrim(binding[0].optString("backdrop", ""));
                                activeTmdbGenres = "";
                                activeTmdbYear =
                                        binding[0] == null ? "" : binding[0].optString("year", "");
                                activeTmdbOverview = "";
                                activeTmdbCast = "";
                                activeTmdbCastCredits.clear();
                                if (binding[0] != null) {
                                    org.json.JSONObject boundStills =
                                            binding[0].optJSONObject("episodeStills");
                                    org.json.JSONObject boundTitles =
                                            binding[0].optJSONObject("episodes");
                                    org.json.JSONObject boundOverviews =
                                            binding[0].optJSONObject("episodeOverviews");
                                    java.util.Set<Integer> epNums = new java.util.LinkedHashSet<>();
                                    for (org.json.JSONObject srcObj :
                                            new org.json.JSONObject[] {
                                                boundTitles, boundOverviews, boundStills
                                            }) {
                                        if (srcObj == null) continue;
                                        java.util.Iterator<String> keys = srcObj.keys();
                                        while (keys.hasNext()) {
                                            try {
                                                int n = Integer.parseInt(keys.next());
                                                if (n > 0) epNums.add(n);
                                            } catch (NumberFormatException ignored) {
                                            }
                                        }
                                    }
                                    for (int epN : epNums) {
                                        String k = String.valueOf(epN);
                                        String epTitle =
                                                boundTitles != null
                                                        ? Cms.optSafeString(boundTitles, k, "")
                                                                .trim()
                                                        : "";
                                        String epOverview =
                                                boundOverviews != null
                                                        ? Cms.optSafeString(boundOverviews, k, "")
                                                                .trim()
                                                        : "";
                                        String stillUrl =
                                                boundStills != null
                                                        ? Cms.optSafeString(boundStills, k, "")
                                                                .trim()
                                                        : "";
                                        if (!epTitle.isEmpty()
                                                || !epOverview.isEmpty()
                                                || !stillUrl.isEmpty()) {
                                            activeTmdbEpisodes.put(
                                                    epN,
                                                    new TmdbService.EpisodeStill(
                                                            epN,
                                                            epTitle,
                                                            epOverview,
                                                            stillUrl,
                                                            "",
                                                            0));
                                        }
                                    }
                                }
                                boolean curDisabled =
                                        MobileSeriesScrape.isScrapeDisabled(a, curSite, v);
                                String scrapedDisplay =
                                        (curDisabled || binding[0] == null)
                                                ? ""
                                                : safeTrim(binding[0].optString("title", ""));
                                String display =
                                        scrapedDisplay.isEmpty() ? v.title : scrapedDisplay;
                                titleView.setText(display);
                                posterTitle.setText(display);
                                syncInlineSheetTitle(inlineSheet[0], display);
                                rebindArtworkAndLogo.run();
                                String cover =
                                        (curDisabled || binding[0] == null)
                                                ? v.poster
                                                : binding[0].optString("poster", v.poster);
                                if (cover != null
                                        && !cover.isEmpty()
                                        && !cover.startsWith("fixture://")
                                        && (curDisabled
                                                || binding[0] != null
                                                || (!lockedHomeHandoffArt[0]
                                                        && !Objects.equals(cover, listing.poster))))
                                    a.poster(cover, posterHook, true);
                                refreshEpisodeTmdbStills(
                                        a, a.root, v.title, activeTmdbEpisodes, binding[0]);
                                if (!curDisabled) {
                                    enrichVerified.run();
                                }
                            };
                    final Runnable applyScrapeStateRefresh =
                            () -> {
                                if (a.current != screen || ticket != a.generation) return;
                                if (a.inlinePlayer != null && !a.inlinePlayer.isClosed()) {
                                    autoEpisodeScrapeKey[0] = "";
                                    refreshBinding.run();
                                    if (refreshSynopsisFromTmdb[0] != null) {
                                        refreshSynopsisFromTmdb[0].run();
                                    }
                                    View bodyHost =
                                            a.root == null
                                                    ? null
                                                    : a.root.findViewWithTag(
                                                            "detail-episodes-body");
                                    EpisodeSelectionState epState =
                                            bodyHost == null
                                                    ? null
                                                    : SELECTION_STATES.get(bodyHost);
                                    LinearLayout epPanel =
                                            epState != null && epState.panelRef != null
                                                    ? epState.panelRef.get()
                                                    : null;
                                    if (epState != null
                                            && epPanel != null
                                            && UiCompat.isAttached(epPanel)) {
                                        renderMobileEpisodes(
                                                a,
                                                curSite,
                                                v,
                                                epState.lineIndex,
                                                epState.page,
                                                epPanel,
                                                epState.remembered,
                                                epState.discoveredSeasons,
                                                epState.discoveredLabels);
                                    }
                                } else {
                                    MobileDetailScreen.show(a, curSite, v, v);
                                }
                            };
                    sActiveScrapeRefreshCallback = applyScrapeStateRefresh;
                    refreshBinding.run();
                    String pKey =
                            (v.title == null ? "" : v.title)
                                    + "|"
                                    + (v.poster == null ? "" : v.poster);
                    final boolean scrapeDisabledForPoster =
                            MobileSeriesScrape.isScrapeDisabled(a, curSite, v);
                    if (!lockedHomeHandoffArt[0]
                            && binding[0] == null
                            && (v.poster == null || !v.poster.startsWith("fixture://"))
                            && !pKey.equals(resolvedPosterKey[0])) {
                        resolvedPosterKey[0] = pKey;
                        resolveHdPortraitPosterCompat(
                                a,
                                v.title,
                                v.year,
                                v.actor,
                                v.director,
                                v.poster,
                                !a.privateMode && !scrapeDisabledForPoster,
                                hdBmp -> {
                                    posterHook.applyPosterBitmap(hdBmp, true);
                                    refreshEpisodeStillBitmaps(a.root, hdBmp);
                                });
                    }
                    for (java.util.Iterator<Cms.Line> it = v.lines.iterator(); it.hasNext(); ) {
                        Cms.Line ln = it.next();
                        if (ln == null || ln.episodes == null) {
                            it.remove();
                            continue;
                        }
                        for (java.util.Iterator<Cms.Episode> epIt = ln.episodes.iterator();
                                epIt.hasNext(); ) {
                            Cms.Episode ep = epIt.next();
                            if (ep == null || isPlaceholderEpisodeUrl(ep.url)) {
                                epIt.remove();
                            }
                        }
                        if (ln.episodes.isEmpty()) it.remove();
                    }
                    if (v.lines.isEmpty()
                            && openingBookmark != null
                            && curSite.searchable
                            && !sameSiteHistoryRetried[0]
                            && trySameSiteRecoverRef[0] != null) {
                        trySameSiteRecoverRef[0].run();
                        return;
                    }
                    loadingDetached[0] = true;
                    detachFromParent(loadingState);
                    synopsisWrap.removeAllViews();
                    playBtnWrap.removeAllViews();
                    detailsBody.removeAllViews();
                    PlaybackLineRules.applyToVideo(a, curSite, v);
                    int resolvedSwitchIdx = -1;
                    if (requestedSwitchLineRef[0] != null) {
                        resolvedSwitchIdx = v.lines.indexOf(requestedSwitchLineRef[0]);
                    }
                    if (resolvedSwitchIdx < 0
                            && requestedSwitchLineIdx[0] >= 0
                            && requestedSwitchLineIdx[0] < v.lines.size()) {
                        resolvedSwitchIdx = requestedSwitchLineIdx[0];
                    }
                    final int explicitSwitchIdx = resolvedSwitchIdx;
                    int defaultLineIdx =
                            explicitSwitchIdx >= 0
                                    ? explicitSwitchIdx
                                    : SourcePreferences.lineIndex(a, curSite, v);
                    int firstLineCount =
                            v.lines.isEmpty() ? 0 : v.lines.get(defaultLineIdx).episodes.size();
                    currentHeroEpCount[0] = firstLineCount;
                    populateHeroPills(a, pillsRow, v, firstLineCount);
                    if (routeSessionRef[0] != null && hasPlayableLines(v)) {
                        routeSessionRef[0].seedCurrentSource(curSite, v);
                    }
                    rerenderRatingsRef[0].run();
                    String rKey =
                            (v.title == null ? "" : v.title) + "|" + (v.year == null ? "" : v.year);
                    if (!isOfflineQaFixture
                            && !a.privateMode
                            && !rKey.equals(resolvedRatingKey[0])) {
                        resolvedRatingKey[0] = rKey;
                        ImmersivePoster.resolveMediaRatings(
                                a,
                                v,
                                ratings -> {
                                    if (a.isFinishing()
                                            || ticket != a.generation
                                            || a.current != screen) return;
                                    if (ratings.douban >= 2.0) {
                                        ratingState.doubanScore = ratings.douban;
                                    }
                                    if (ratings.rtPercent >= 1 && ratingState.rtPercent <= 0) {
                                        ratingState.rtPercent = ratings.rtPercent;
                                    }
                                    if (ratings.hasMetadata()) {
                                        if (!ratings.doubanId.isEmpty()) {
                                            activeDoubanId = ratings.doubanId;
                                            activeDoubanVideoKey = tmdbVideoKey(curSite, v);
                                        }
                                        if (!ratings.year.isEmpty()) {
                                            activeDoubanYear = ratings.year;
                                        }
                                        if (!ratings.countries.isEmpty()) {
                                            activeDoubanCountries = ratings.countries;
                                        }
                                        if (!ratings.genres.isEmpty()) {
                                            activeDoubanGenres = ratings.genres;
                                        }
                                        if (!ratings.category.isEmpty()) {
                                            activeDoubanCategory = ratings.category;
                                        }
                                        refreshHeroMeta.run();
                                        if (!ratings.doubanId.isEmpty()) {
                                            backfillCanonicalIdentity(
                                                    a,
                                                    curSite,
                                                    v,
                                                    activeTmdbKeyForVideo(curSite, v),
                                                    ratings.doubanId,
                                                    ratings.year);
                                            if (onCanonicalIdentityResolvedRef[0] != null) {
                                                onCanonicalIdentityResolvedRef[0].run();
                                            }
                                        }
                                    }
                                    ratingState.doubanSettled = true;
                                    rerenderRatingsRef[0].run();
                                    if (ratings.hasMetadata()) {
                                        rebindArtworkAndLogo.run();
                                    }
                                    if (refreshSynopsisFromTmdb[0] != null) {
                                        refreshSynopsisFromTmdb[0].run();
                                    }
                                });
                    }

                    // Borderless Synopsis + Stadium-Shaped HD Actor Portrait Nameplates Row
                    final HorizontalScrollView castScroll = new HorizontalScrollView(a);
                    castScroll.setTag("detail-cast-avatars-row");
                    castScroll.setHorizontalScrollBarEnabled(false);
                    castScroll.setClipToPadding(false);
                    final LinearLayout castRow = a.row();
                    castRow.setGravity(Gravity.TOP);
                    castScroll.addView(castRow);
                    castScroll.setVisibility(View.GONE);

                    final String[] lastCastFetchSig = {""};
                    final Runnable refreshCastStrip =
                            () -> {
                                String rawActor =
                                        (v.actor != null && !v.actor.trim().isEmpty())
                                                ? v.actor
                                                : activeTmdbCast;
                                String rawDir = v.director == null ? "" : v.director;
                                String dbIdNow = activeDoubanIdForVideo(curSite, v);
                                String sig =
                                        (v.title == null ? "" : v.title)
                                                + "|"
                                                + dbIdNow
                                                + "|"
                                                + rawActor
                                                + "|"
                                                + rawDir
                                                + "|"
                                                + activeTmdbCastCredits.size();
                                if (sig.equals(lastCastFetchSig[0])
                                        && castRow.getChildCount() > 0) {
                                    return;
                                }
                                lastCastFetchSig[0] = sig;
                                List<TmdbService.CastCredit> tmdbSnap =
                                        new ArrayList<>(activeTmdbCastCredits);
                                // Render seed nameplates immediately, then hydrate online portraits
                                // asynchronously after a short breather so detail & playback
                                // sockets stay completely uncontested.
                                List<MobileCastAvatarService.CastMember> seedNow =
                                        MobileCastAvatarService.buildCombinedSeedCast(
                                                rawDir, rawActor, tmdbSnap);
                                if (!seedNow.isEmpty()
                                        && (castRow.getChildCount() == 0 || !tmdbSnap.isEmpty())) {
                                    renderStadiumCastNameplates(
                                            a, p, castScroll, castRow, seedNow, curSite, v);
                                }
                                a.ui.postDelayed(
                                        () -> {
                                            if (a.isFinishing()
                                                    || ticket != a.generation
                                                    || a.current != screen) return;
                                            MobileCastAvatarService.fetchCastAsync(
                                                    a,
                                                    v.title,
                                                    v.year,
                                                    rawDir,
                                                    rawActor,
                                                    dbIdNow,
                                                    tmdbSnap,
                                                    members -> {
                                                        if (a.isFinishing()
                                                                || ticket != a.generation
                                                                || a.current != screen) return;
                                                        renderStadiumCastNameplates(
                                                                a,
                                                                p,
                                                                castScroll,
                                                                castRow,
                                                                members,
                                                                curSite,
                                                                v);
                                                    });
                                        },
                                        380L);
                            };

                    final Runnable renderSynopsisCard =
                            () -> {
                                detachFromParent(castScroll);
                                synopsisWrap.removeAllViews();
                                String matchedSynopsis =
                                        binding[0] == null
                                                ? ""
                                                : binding[0].optString("synopsis", "");
                                String primaryDesc =
                                        sanitizeSynopsisText(
                                                !matchedSynopsis.isEmpty()
                                                        ? matchedSynopsis
                                                        : v.description);
                                if (primaryDesc.isEmpty() && !activeTmdbOverview.isEmpty()) {
                                    primaryDesc = sanitizeSynopsisText(activeTmdbOverview);
                                }
                                final String descRaw = primaryDesc;
                                String rawActor =
                                        (v.actor != null && !v.actor.trim().isEmpty())
                                                ? MobileCastAvatarService.sanitizeRawCastMarkup(
                                                        v.actor)
                                                : activeTmdbCast;
                                final String castRaw =
                                        (rawActor != null && !rawActor.trim().isEmpty())
                                                ? "演职员：" + sanitizeSynopsisText(rawActor)
                                                : "";
                                List<String> castList = parseCastNames(rawActor);
                                if (!descRaw.isEmpty() || !castRaw.isEmpty()) {
                                    LinearLayout synCard = a.vertical();
                                    synCard.setTag("ohos-borderless-synopsis");
                                    synCard.setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(4));

                                    final boolean tabletLandCastVisible =
                                            hostRef[0] != null
                                                    && DetailPostureHost.isTabletLandscapeTwoPane(
                                                            hostRef[0].activeSpec);
                                    final TextView descTv =
                                            a.text(
                                                    descRaw.isEmpty() ? castRaw : descRaw,
                                                    13.6f,
                                                    DETAIL_INK_SECONDARY);
                                    descTv.setTag("detail-synopsis-text");
                                    descTv.setHorizontallyScrolling(false);
                                    descTv.setLineSpacing(a.dp(4f), 1.04f);
                                    descTv.setMaxLines(tabletLandCastVisible ? 5 : 3);
                                    descTv.setEllipsize(TextUtils.TruncateAt.END);
                                    synCard.addView(descTv, new LinearLayout.LayoutParams(-1, -2));

                                    final TextView castTv =
                                            a.text(castRaw, 12f, DETAIL_INK_TERTIARY);
                                    castTv.setTag("detail-cast-text");
                                    castTv.setHorizontallyScrolling(false);
                                    castTv.setPadding(0, a.dp(6), 0, 0);
                                    castTv.setMaxLines(3);
                                    castTv.setEllipsize(TextUtils.TruncateAt.END);
                                    castTv.setVisibility(
                                            tabletLandCastVisible ? View.VISIBLE : View.GONE);
                                    if (!descRaw.isEmpty() && !castRaw.isEmpty()) {
                                        synCard.addView(
                                                castTv, new LinearLayout.LayoutParams(-1, -2));
                                    }

                                    LinearLayout toggleRow = a.row();
                                    toggleRow.setGravity(Gravity.CENTER_VERTICAL);
                                    toggleRow.setPadding(0, a.dp(6), 0, 0);
                                    final TextView toggleHint =
                                            a.text("展开简介", 12f, DETAIL_INK_ACCENT);
                                    toggleHint.setTypeface(null, Typeface.BOLD);
                                    toggleRow.addView(toggleHint);
                                    final MobileIcons.IconView toggleChevron =
                                            MobileIcons.create(
                                                    a,
                                                    MobileIcons.IC_CHEVRON_DOWN,
                                                    12f,
                                                    DETAIL_INK_ACCENT);
                                    LinearLayout.LayoutParams tcLp =
                                            new LinearLayout.LayoutParams(a.dp(12), a.dp(12));
                                    tcLp.leftMargin = a.dp(3);
                                    toggleRow.addView(toggleChevron, tcLp);
                                    synCard.addView(
                                            toggleRow, new LinearLayout.LayoutParams(-1, -2));

                                    final boolean[] expanded = {false};
                                    synCard.setOnClickListener(
                                            view -> {
                                                boolean keepCastVisible =
                                                        hostRef[0] != null
                                                                && DetailPostureHost
                                                                        .isTabletLandscapeTwoPane(
                                                                                hostRef[0]
                                                                                        .activeSpec);
                                                expanded[0] = !expanded[0];
                                                if (expanded[0]) {
                                                    descTv.setMaxLines(Integer.MAX_VALUE);
                                                    descTv.setEllipsize(null);
                                                    castTv.setMaxLines(Integer.MAX_VALUE);
                                                    castTv.setEllipsize(null);
                                                } else {
                                                    descTv.setMaxLines(keepCastVisible ? 5 : 3);
                                                    descTv.setEllipsize(TextUtils.TruncateAt.END);
                                                    castTv.setMaxLines(3);
                                                    castTv.setEllipsize(TextUtils.TruncateAt.END);
                                                }
                                                MobileMotion.crossfadeText(
                                                        toggleHint, expanded[0] ? "收起简介" : "展开简介");
                                                float targetRot = expanded[0] ? 180f : 0f;
                                                if (MobileMotion.isReduced(a)) {
                                                    toggleChevron.setRotation(targetRot);
                                                } else {
                                                    toggleChevron
                                                            .animate()
                                                            .rotation(targetRot)
                                                            .setDuration(
                                                                    MotionTokens.DURATION_FAST_MS)
                                                            .setInterpolator(
                                                                    MotionTokens
                                                                            .createStandardInterpolator())
                                                            .start();
                                                }
                                                if (!descRaw.isEmpty()
                                                        && !castRaw.isEmpty()
                                                        && castList.isEmpty()) {
                                                    if (keepCastVisible) {
                                                        castTv.setVisibility(View.VISIBLE);
                                                    } else {
                                                        MobileMotion.animateExpandCollapse(
                                                                castTv, expanded[0]);
                                                    }
                                                }
                                            });
                                    synopsisWrap.addView(
                                            synCard, new LinearLayout.LayoutParams(-1, -2));
                                }

                                LinearLayout.LayoutParams csLp =
                                        new LinearLayout.LayoutParams(-1, -2);
                                csLp.topMargin = a.dp(12);
                                synopsisWrap.addView(castScroll, csLp);
                                if (hostRef[0] != null) {
                                    hostRef[0].syncHorizontalStripsBleed();
                                }
                                refreshCastStrip.run();
                            };
                    refreshSynopsisFromTmdb[0] =
                            () -> {
                                renderSynopsisCard.run();
                            };
                    renderSynopsisCard.run();

                    if (v.lines.isEmpty()) {
                        // Preserve any fetched catalog/playlist metadata onto listing before
                        // auto-resolving real playable sources from the user's subscriptions.
                        if (v.description != null && !v.description.trim().isEmpty()) {
                            listing.description = v.description;
                        }
                        if (v.actor != null && !v.actor.trim().isEmpty()) listing.actor = v.actor;
                        if (v.director != null && !v.director.trim().isEmpty()) {
                            listing.director = v.director;
                        }
                        if (v.poster != null && !v.poster.trim().isEmpty()) {
                            listing.poster = v.poster;
                        }
                        if (!isPlaceholderMeta(v.year)) listing.year = v.year;
                        if (!isPlaceholderMeta(v.area)) listing.area = v.area;
                        if (!isPlaceholderMeta(v.genre)) listing.genre = v.genre;
                        if (v.doubanId != null && !v.doubanId.trim().isEmpty()) {
                            listing.doubanId = v.doubanId;
                        }
                        srcDownIcon.setVisibility(View.VISIBLE);
                        if (!autoCrossSourceTriggered[0]
                                && shouldAutoResolveAlternateSourcesForEmptyDetail(
                                        curSite, v, null)) {
                            autoCrossSourceTriggered[0] = true;
                            bgMultiSourceStarted[0] = true;
                            attachLoadingStateInDetailsBody(
                                    loadingState, detailsBody, loadingDetached);
                            loadingState.setText("当前片单暂无播放地址，正在从其他订阅源匹配《" + v.title + "》…");
                            sourceTopBtn.setText("匹配线路…");
                            resolveCuratedFromUserSources(
                                    a,
                                    v,
                                    activeSiteRef,
                                    sourceTopBtn,
                                    syncFavStyle,
                                    playBtnWrap,
                                    loadingState,
                                    detailsBody,
                                    presentRef[0],
                                    curSite != null ? curSite.key : null);
                            return;
                        }
                        sourceTopBtn.setText(curSite.name);
                        TextView empty = a.text("暂未获取到可播放的剧集资源", 14, DETAIL_INK_SECONDARY);
                        empty.setGravity(Gravity.CENTER);
                        empty.setPadding(a.dp(4), a.dp(20), a.dp(4), a.dp(20));
                        detailsBody.addView(empty, new LinearLayout.LayoutParams(-1, -2));
                        return;
                    }

                    final boolean crossSourceMergeEnabled = CrossSourceHistoryMerger.isEnabled(a);
                    String resolvedTmdbKeyForLookup =
                            CrossSourceHistoryMerger.resolveTmdbKey(
                                    a, curSite, v, activeTmdbId, activeTmdbIsTv);
                    String resolvedDoubanIdForLookup =
                            CrossSourceHistoryMerger.resolveDoubanId(
                                    a, curSite, v, activeDoubanIdForVideo(curSite, v));
                    String resolvedYearForLookup = activeMediaYearForVideo(curSite, v);
                    CrossSourceHistoryMerger.BookmarkMatchResult mergedBmResult =
                            CrossSourceHistoryMerger.findBestBookmarkForVideo(
                                    a.watchHistory(),
                                    curSite,
                                    v,
                                    resolvedTmdbKeyForLookup,
                                    resolvedDoubanIdForLookup,
                                    resolvedYearForLookup,
                                    crossSourceMergeEnabled);
                    WatchHistory.Entry bookmark =
                            mergedBmResult != null ? mergedBmResult.bookmark : null;
                    bookmark =
                            CatalogScreen.preferNewerTvBookmark(
                                    a.config == null ? null : a.config.sites,
                                    curSite,
                                    bookmark,
                                    a.historyFallbackBookmark);
                    if (a.historyFallbackBookmark != null) {
                        boolean fbMatches =
                                (WatchHistory.matchesSite(a.historyFallbackBookmark, curSite)
                                                && (Objects.equals(
                                                                a.historyFallbackBookmark.id, v.id)
                                                        || sameSiteHistoryRetried[0]))
                                        || sameHistoryTitle(
                                                a.historyFallbackBookmark.title, v.title)
                                        || (crossSourceMergeEnabled
                                                && CrossSourceHistoryMerger.matchKind(
                                                                CrossSourceHistoryMerger
                                                                        .extractIdentity(
                                                                                curSite,
                                                                                v,
                                                                                resolvedTmdbKeyForLookup,
                                                                                resolvedDoubanIdForLookup,
                                                                                resolvedYearForLookup),
                                                                CrossSourceHistoryMerger
                                                                        .extractIdentity(
                                                                                a.historyFallbackBookmark))
                                                        > CrossSourceHistoryMerger.MATCH_NONE);
                        if (fbMatches
                                && (bookmark == null
                                        || a.historyFallbackBookmark.updated > bookmark.updated)) {
                            bookmark = WatchHistory.cloneEntry(a.historyFallbackBookmark);
                        }
                    }
                    if (bookmark == null
                            && openingBookmark != null
                            && (WatchHistory.matchesSite(openingBookmark, curSite)
                                    || sameHistoryTitle(openingBookmark.title, v.title))) {
                        bookmark = openingBookmark;
                    }
                    final WatchHistory.Entry remembered = bookmark;
                    final boolean rememberedFromCrossSource =
                            remembered != null && !WatchHistory.matchesSite(remembered, curSite);

                    // Reset per-presentation user-selection state so a vanished original drive
                    // prompts re-selection until the user explicitly chooses another line/episode.
                    resetDetailSelectionState();

                    // Full-Width Accent Stadium Play Button
                    final boolean presentAiUnlocked = !a.isTvDevice() && AiBetaGate.isUnlocked(a);
                    final int presentStoredCleanMode =
                            !a.isTvDevice()
                                    ? a.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 0)
                                    : 0;
                    SeasonMeta curSeason = parseSeasonMeta(v.title);
                    PrimaryPlayAction resolvedAction;
                    if (explicitSwitchIdx >= 0) {
                        Cms.Line explicitLine = v.lines.get(explicitSwitchIdx);
                        boolean sameBookmarkLine =
                                remembered != null
                                        && !rememberedFromCrossSource
                                        && HistoryResumeMatcher.isSameBookmarkLine(
                                                explicitLine, remembered);
                        if (rememberedFromCrossSource
                                || (!sameBookmarkLine && crossSourceMergeEnabled)) {
                            resolvedAction =
                                    resolveCrossSourcePlayAction(
                                            a,
                                            curSite,
                                            v,
                                            defaultLineIdx,
                                            remembered,
                                            true,
                                            explicitLine,
                                            -1,
                                            false,
                                            presentAiUnlocked,
                                            presentStoredCleanMode);
                        } else {
                            int matchedSameIdx =
                                    sameBookmarkLine
                                            ? Math.max(
                                                    0,
                                                    HistoryResumeMatcher.findMatchedEpisodeIndex(
                                                            explicitLine, remembered))
                                            : 0;
                            resolvedAction =
                                    resolvePrimaryPlayAction(
                                            v,
                                            explicitSwitchIdx,
                                            remembered,
                                            true,
                                            explicitLine,
                                            matchedSameIdx,
                                            false,
                                            presentAiUnlocked,
                                            presentStoredCleanMode);
                        }
                    } else if (rememberedFromCrossSource) {
                        resolvedAction =
                                resolveCrossSourcePlayAction(
                                        a,
                                        curSite,
                                        v,
                                        defaultLineIdx,
                                        remembered,
                                        false,
                                        null,
                                        -1,
                                        false,
                                        presentAiUnlocked,
                                        presentStoredCleanMode);
                    } else {
                        resolvedAction =
                                resolvePrimaryPlayAction(
                                        v,
                                        defaultLineIdx,
                                        remembered,
                                        false,
                                        null,
                                        -1,
                                        presentAiUnlocked,
                                        presentStoredCleanMode);
                    }
                    final PrimaryPlayAction initialPlayAction = resolvedAction;
                    latestResolvedActionRef[0] = initialPlayAction;
                    final boolean actionMatchedBookmark;
                    if (remembered == null
                            || initialPlayAction.requiresReselection
                            || initialPlayAction.line == null
                            || initialPlayAction.episode == null) {
                        actionMatchedBookmark = false;
                    } else if (rememberedFromCrossSource) {
                        HistoryResumeMatcher.EpisodeMatch cm =
                                HistoryResumeMatcher.matchEpisodeOnSpecificLine(
                                        v, initialPlayAction.line, remembered, true);
                        actionMatchedBookmark =
                                cm != null && cm.episode == initialPlayAction.episode;
                    } else if (HistoryResumeMatcher.isSameBookmarkLine(
                            initialPlayAction.line, remembered)) {
                        actionMatchedBookmark =
                                HistoryResumeMatcher.matchesBookmarkSelection(
                                        initialPlayAction.line,
                                        initialPlayAction.episode,
                                        initialPlayAction.episodeIndex,
                                        remembered);
                    } else if (explicitSwitchIdx >= 0 && crossSourceMergeEnabled) {
                        HistoryResumeMatcher.EpisodeMatch cm =
                                HistoryResumeMatcher.matchEpisodeOnSpecificLine(
                                        v, initialPlayAction.line, remembered, true);
                        actionMatchedBookmark =
                                cm != null && cm.episode == initialPlayAction.episode;
                    } else {
                        actionMatchedBookmark = false;
                    }
                    int remEpNum =
                            remembered != null && remembered.index >= 0 ? remembered.index + 1 : 1;
                    String remDisplayLine = remembered != null ? remembered.line : "";
                    if (actionMatchedBookmark && initialPlayAction.line != null) {
                        remEpNum = initialPlayAction.episodeIndex + 1;
                        if ((rememberedFromCrossSource
                                        || HistoryResumeMatcher.isSameBookmarkLine(
                                                initialPlayAction.line, remembered))
                                && initialPlayAction.line.name != null
                                && !initialPlayAction.line.name.isEmpty()) {
                            remDisplayLine = initialPlayAction.line.name;
                        }
                    }

                    final Button playBtn = new Button(a);
                    playBtn.setTag("detail-play");
                    playBtn.setAllCaps(false);
                    playBtn.setMaxLines(1);
                    playBtn.setSingleLine(true);
                    playBtn.setEllipsize(TextUtils.TruncateAt.END);
                    playBtn.setGravity(Gravity.CENTER);
                    playBtn.setIncludeFontPadding(false);
                    playBtn.setTextSize(15.5f);
                    playBtn.setTypeface(null, Typeface.BOLD);
                    playBtn.setTextColor(p.accentOnFill);
                    playBtn.setBackground(MobileTheme.ohosDetailPrimaryPlayBg(a));
                    playBtn.setPadding(a.dp(28), 0, a.dp(28), 0);
                    UiCompat.setElevation(playBtn, a.dp(3f));
                    MobileMotion.bindTactilePress(playBtn, 0.96f);
                    bindPrimaryPlayButton(
                            a,
                            curSite,
                            v,
                            playBtn,
                            initialPlayAction,
                            rememberedFromCrossSource && actionMatchedBookmark);
                    int playBtnH = Math.max(a.dp(48), resolveLiveMinTouchPx(a));
                    playBtn.setMinimumHeight(playBtnH);
                    playBtn.setMinWidth(a.dp(136));
                    playBtn.setMaxWidth(Math.max(a.dp(200), a.windowWidth() - a.dp(44)));

                    // Primary Action Row: adaptive-width centered [播放 / 继续播放] CTA pill
                    // sized dynamically to its label text rather than fixed full width.
                    LinearLayout actionRow = a.row();
                    actionRow.setTag("detail-primary-actions-row");
                    actionRow.setGravity(Gravity.CENTER);
                    actionRow.addView(
                            playBtn,
                            new LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT, playBtnH));
                    playBtnWrap.addView(actionRow, new LinearLayout.LayoutParams(-1, -2));

                    final TextView[] bmInfoRef = {null};
                    if (remembered != null
                            && (!rememberedFromCrossSource || actionMatchedBookmark)) {
                        String bmEpTitle =
                                formatPlayEpisodeLabel(
                                        actionMatchedBookmark && initialPlayAction.episode != null
                                                ? initialPlayAction.episode.name
                                                : remembered.episode,
                                        remEpNum,
                                        presentAiUnlocked,
                                        presentStoredCleanMode);
                        String bmSummary;
                        if (rememberedFromCrossSource) {
                            String originName =
                                    CrossSourceHistoryMerger.resolveSiteDisplayName(
                                            a.config != null ? a.config.sites : null,
                                            remembered.site);
                            int showPos = initialPlayAction.resumePositionMs;
                            bmSummary =
                                    showPos > 0
                                            ? "已同步跨源进度 ["
                                                    + bmEpTitle
                                                    + "] 至 "
                                                    + PlaybackController.formatTime(showPos)
                                                    + (originName.isEmpty()
                                                            ? ""
                                                            : (" · 来源：" + originName))
                                            : "已同步跨源进度 ["
                                                    + bmEpTitle
                                                    + "]"
                                                    + (originName.isEmpty()
                                                            ? ""
                                                            : (" · 来源：" + originName));
                        } else {
                            bmSummary =
                                    remembered.position > 0
                                            ? "已观看 ["
                                                    + bmEpTitle
                                                    + "] 至 "
                                                    + PlaybackController.formatTime(
                                                            remembered.position)
                                                    + " · 线路："
                                                    + remDisplayLine
                                            : "已观看 [" + bmEpTitle + "] · 线路：" + remDisplayLine;
                            if (initialPlayAction.requiresReselection) {
                                bmSummary = bmSummary + "（原线路或集数已变更，请在下方重选）";
                            }
                        }
                        TextView bmInfo = a.text(bmSummary, 12, DETAIL_INK_SECONDARY);
                        bmInfo.setTag("detail-history-summary");
                        bmInfo.setSingleLine(true);
                        bmInfo.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                        bmInfo.setGravity(Gravity.CENTER);
                        bmInfo.setPadding(a.dp(8), a.dp(8), a.dp(8), 0);
                        playBtnWrap.addView(bmInfo, new LinearLayout.LayoutParams(-1, -2));
                        bmInfoRef[0] = bmInfo;
                    }

                    // Late-resolved TMDB/Douban alias match: if the initial render didn't have a
                    // cross-source bookmark yet (e.g. English vs Chinese title across sources),
                    // dynamically surface the newly matched cross-source progress once TMDB/Douban
                    // finishes resolving.
                    final long initialBookmarkUpdated =
                            (remembered != null
                                            && (!rememberedFromCrossSource
                                                    || actionMatchedBookmark))
                                    ? remembered.updated
                                    : 0L;
                    onCanonicalIdentityResolvedRef[0] =
                            () -> {
                                if (!CrossSourceHistoryMerger.isEnabled(a)
                                        || a.isFinishing()
                                        || ticket != a.generation
                                        || a.current != screen
                                        || v != activeVideoRef[0]
                                        || userSelectedDetailTarget
                                        || (a.inlinePlayer != null
                                                && !isInlinePlayerClosed(a.inlinePlayer))) {
                                    return;
                                }
                                String lateTmdb =
                                        CrossSourceHistoryMerger.resolveTmdbKey(
                                                a, curSite, v, activeTmdbId, activeTmdbIsTv);
                                String lateDouban =
                                        CrossSourceHistoryMerger.resolveDoubanId(
                                                a, curSite, v, activeDoubanIdForVideo(curSite, v));
                                String lateYear = activeMediaYearForVideo(curSite, v);
                                CrossSourceHistoryMerger.BookmarkMatchResult lateRes =
                                        CrossSourceHistoryMerger.findBestBookmarkForVideo(
                                                a.watchHistory(),
                                                curSite,
                                                v,
                                                lateTmdb,
                                                lateDouban,
                                                lateYear,
                                                true);
                                if (lateRes == null
                                        || !lateRes.fromCrossSource
                                        || lateRes.bookmark == null
                                        || lateRes.bookmark.updated <= initialBookmarkUpdated) {
                                    return;
                                }
                                Cms.Video playableLate =
                                        MobileDetailRoutePicker.filterPlayableLinesView(
                                                a, curSite, v);
                                HistoryResumeMatcher.EpisodeMatch lateMatch =
                                        playableLate != null && !playableLate.lines.isEmpty()
                                                ? HistoryResumeMatcher.matchEpisodeForFailover(
                                                        playableLate, lateRes.bookmark)
                                                : HistoryResumeMatcher.matchEpisodeForFailover(
                                                        v, lateRes.bookmark);
                                if (lateMatch == null
                                        || lateMatch.line == null
                                        || lateMatch.episode == null) {
                                    return;
                                }
                                int epIdx =
                                        lateMatch.line.episodes != null
                                                ? Math.max(
                                                        0,
                                                        lateMatch.line.episodes.indexOf(
                                                                lateMatch.episode))
                                                : 0;
                                int resumePos =
                                        HistoryResumeMatcher.resolveFailoverResumePositionMs(
                                                lateMatch, lateRes.bookmark);
                                String epLbl =
                                        formatPlayEpisodeLabel(
                                                lateMatch.episode.name,
                                                epIdx + 1,
                                                presentAiUnlocked,
                                                presentStoredCleanMode);
                                PrimaryPlayAction lateAction =
                                        new PrimaryPlayAction(
                                                false,
                                                epLbl,
                                                lateMatch.line,
                                                lateMatch.episode,
                                                epIdx,
                                                resumePos);
                                latestResolvedActionRef[0] = lateAction;
                                bindPrimaryPlayButton(a, curSite, v, playBtn, lateAction, true);
                                String originName =
                                        CrossSourceHistoryMerger.resolveSiteDisplayName(
                                                a.config != null ? a.config.sites : null,
                                                lateRes.bookmark.site);
                                String viaTag =
                                        CrossSourceHistoryMerger.matchBadgeLabel(lateRes.matchKind);
                                String lateSummary =
                                        resumePos > 0
                                                ? "已通过 "
                                                        + viaTag
                                                        + " 同步跨源进度 ["
                                                        + epLbl
                                                        + "] 至 "
                                                        + PlaybackController.formatTime(resumePos)
                                                        + (originName.isEmpty()
                                                                ? ""
                                                                : (" · 来源：" + originName))
                                                : "已通过 "
                                                        + viaTag
                                                        + " 同步跨源进度 ["
                                                        + epLbl
                                                        + "]"
                                                        + (originName.isEmpty()
                                                                ? ""
                                                                : (" · 来源：" + originName));
                                if (bmInfoRef[0] == null) {
                                    TextView bmInfo = a.text(lateSummary, 12, DETAIL_INK_SECONDARY);
                                    bmInfo.setTag("detail-history-summary");
                                    bmInfo.setSingleLine(true);
                                    bmInfo.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                                    bmInfo.setGravity(Gravity.CENTER);
                                    bmInfo.setPadding(a.dp(8), a.dp(8), a.dp(8), 0);
                                    playBtnWrap.addView(
                                            bmInfo, new LinearLayout.LayoutParams(-1, -2));
                                    bmInfoRef[0] = bmInfo;
                                } else {
                                    bmInfoRef[0].setText(lateSummary);
                                }
                            };

                    int initLine = defaultLineIdx, initPage = 0;
                    if (explicitSwitchIdx >= 0 && explicitSwitchIdx < v.lines.size()) {
                        initLine = explicitSwitchIdx;
                        requestedSwitchLineIdx[0] = -1;
                        requestedSwitchLineRef[0] = null;
                        userSelectedDetailTarget = true;
                        userExplicitlySwitchedLine = true;
                        Cms.Line swLine = v.lines.get(initLine);
                        selectedEpisodeLine = swLine.name;
                        selectedEpisodeLineId = swLine.lineId();
                        selectedEpisodeLineIndex = initLine;
                        if (initialPlayAction.line == swLine && !swLine.episodes.isEmpty()) {
                            int remIdx = Math.max(0, initialPlayAction.episodeIndex);
                            initPage =
                                    (activeVideoDescending
                                                    ? swLine.episodes.size() - 1 - remIdx
                                                    : remIdx)
                                            / 50;
                        }
                    } else {
                        requestedSwitchLineIdx[0] = -1;
                        requestedSwitchLineRef[0] = null;
                        if (actionMatchedBookmark && initialPlayAction.line != null) {
                            int matchedIdx = v.lines.indexOf(initialPlayAction.line);
                            if (matchedIdx >= 0) {
                                initLine = matchedIdx;
                                int remIdx = Math.max(0, initialPlayAction.episodeIndex);
                                initPage =
                                        (activeVideoDescending
                                                        ? initialPlayAction.line.episodes.size()
                                                                - 1
                                                                - remIdx
                                                        : remIdx)
                                                / 50;
                            }
                        }
                    }

                    LinearLayout episodePanel = a.vertical();
                    episodePanel.setTag("detail-episodes");
                    disableClippingCompat(episodePanel);
                    detailsBody.addView(episodePanel, new LinearLayout.LayoutParams(-1, -2));

                    final Map<Integer, Cms.Video> discoveredSeasons = new TreeMap<>();
                    final Map<Integer, String> discoveredLabels = new TreeMap<>();
                    discoveredSeasons.put(curSeason.seasonNumber, v);
                    discoveredLabels.put(curSeason.seasonNumber, curSeason.seasonLabel);

                    renderMobileEpisodes(
                            a,
                            curSite,
                            v,
                            initLine,
                            initPage,
                            episodePanel,
                            remembered,
                            discoveredSeasons,
                            discoveredLabels);
                    syncSourceTopPillLabel.run();
                    if (!bgMultiSourceStarted[0]
                            && !isOfflineQaFixture
                            && routeSessionRef[0] != null) {
                        bgMultiSourceStarted[0] = true;
                        final MobileDetailRoutePicker.DetailRouteSession bgSession =
                                routeSessionRef[0];
                        if (MobileCuratedDiscovery.isCuratedSite(curSite) || !hasPlayableLines(v)) {
                            a.ui.postDelayed(
                                    () -> {
                                        if (a.isFinishing()
                                                || ticket != a.generation
                                                || a.current != screen) return;
                                        bgSession.startStreamingDepot(
                                                bgSession.activeDepotId(), false, false, null);
                                    },
                                    450L);
                        } else {
                            // Already-playable non-curated source: hydrate warm in-memory route
                            // matches in O(1) without launching a background multi-source spider
                            // storm; full depot streaming starts lazily on demand when opening the
                            // route switcher popover.
                            bgSession.hydrateCachedOnly(bgSession.activeDepotId());
                        }
                    }
                    populateRelatedSeasons(
                            a,
                            curSite,
                            v,
                            episodePanel,
                            initLine,
                            initPage,
                            remembered,
                            discoveredSeasons,
                            discoveredLabels);
                };
        presentRef[0] = present;

        final Runnable showUnavailableFallback =
                () -> {
                    if (openingBookmark != null
                            && !a.historyFallbackInFlight
                            && CatalogScreen.hasAlternativeHistorySources(a, s.key)) {
                        if (!a.isTvDevice()) {
                            ensureLoadingStateVisible(loadingState, detailsBody, loadingDetached);
                            loadingState.setText("原片源暂不可用，正在从当前订阅匹配《" + listing.title + "》…");
                            resolveCuratedFromUserSources(
                                    a,
                                    listing,
                                    activeSiteRef,
                                    sourceTopBtn,
                                    syncFavStyle,
                                    playBtnWrap,
                                    loadingState,
                                    detailsBody,
                                    present,
                                    s.key);
                            return;
                        }
                        a.historyFallbackBookmark = null;
                        CatalogScreen.resumeHistoryFromAlternativeSources(
                                a, openingBookmark, s.key, "原片源链接已失效", true);
                        return;
                    }
                    ensureLoadingStateVisible(loadingState, detailsBody, loadingDetached);
                    loadingState.setText("暂未获取到可播放的剧集资源");
                    syncSourceTopPillLabel.run();
                };

        final MobileDetailRoutePicker.SourceApplier mainRouteApplier =
                (pickedSite, pickedVideo, pickedLineIdx, userInitiated) -> {
                    if (!isDetailSessionActive(a, hostRef[0], ticket, screen)
                            || pickedSite == null
                            || pickedVideo == null) {
                        return;
                    }
                    boolean wasInlinePlaying =
                            a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer);
                    if (wasInlinePlaying && CrossSourceHistoryMerger.isEnabled(a)) {
                        WatchHistory.Entry liveSnap = a.inlinePlayer.snapshotCurrentBookmark();
                        a.inlinePlayer.flushHistoryProgress();
                        if (liveSnap != null) {
                            a.historyFallbackBookmark = liveSnap;
                        }
                    }
                    activeSiteRef[0] = pickedSite;
                    sourceTopBtn.setText(
                            MobileDetailRoutePicker.cleanSiteDisplayName(pickedSite.name));
                    syncFavStyle.run();
                    if (pickedLineIdx >= 0
                            && pickedVideo.lines != null
                            && pickedLineIdx < pickedVideo.lines.size()) {
                        requestedSwitchLineIdx[0] = pickedLineIdx;
                        requestedSwitchLineRef[0] = pickedVideo.lines.get(pickedLineIdx);
                    } else {
                        requestedSwitchLineIdx[0] = -1;
                        requestedSwitchLineRef[0] = null;
                    }
                    try {
                        present.accept(pickedVideo);
                    } catch (Exception e) {
                        AppLog.w("MobileDetailScreen", "apply switched source failed", e);
                    }
                    syncSourceTopPillLabel.run();
                    if (userInitiated) {
                        PrimaryPlayAction switchedAction = latestResolvedActionRef[0];
                        String cleanSiteName =
                                MobileDetailRoutePicker.cleanSiteDisplayName(pickedSite.name);
                        if (wasInlinePlaying
                                && CrossSourceHistoryMerger.isEnabled(a)
                                && switchedAction != null
                                && !switchedAction.requiresReselection
                                && switchedAction.line != null
                                && switchedAction.episode != null) {
                            int carryMs = Math.max(0, switchedAction.resumePositionMs);
                            a.resumeAt = carryMs;
                            handleDetailEpisodeTap(
                                    a,
                                    pickedSite,
                                    pickedVideo,
                                    switchedAction.line,
                                    switchedAction.episode,
                                    switchedAction.episodeIndex + 1,
                                    true);
                            if (carryMs >= 5000) {
                                a.toast(
                                        "已换源至「"
                                                + cleanSiteName
                                                + "」· 从 "
                                                + PlaybackController.formatTime(carryMs)
                                                + " 继续");
                            } else {
                                a.toast("已换源至「" + cleanSiteName + "」");
                            }
                            return;
                        }
                        String lineSuffix =
                                pickedLineIdx >= 0
                                                && switchedAction != null
                                                && switchedAction.line != null
                                                && switchedAction.line.name != null
                                                && !switchedAction.line.name.isEmpty()
                                        ? (" · " + switchedAction.line.name)
                                        : (pickedLineIdx >= 0
                                                        && pickedVideo.lines != null
                                                        && pickedLineIdx < pickedVideo.lines.size()
                                                ? (" · "
                                                        + pickedVideo.lines.get(pickedLineIdx).name)
                                                : (" · "
                                                        + (pickedVideo.lines == null
                                                                ? 0
                                                                : pickedVideo.lines.size())
                                                        + "条线路"));
                        String resumeSuffix =
                                switchedAction != null && switchedAction.resumePositionMs >= 5000
                                        ? (" · 可从 "
                                                + PlaybackController.formatTime(
                                                        switchedAction.resumePositionMs)
                                                + " 继续")
                                        : "";
                        a.toast("已切换至「" + cleanSiteName + "」" + lineSuffix + resumeSuffix);
                    }
                };
        final MobileDetailRoutePicker.StatusObserver mainRouteObserver =
                new MobileDetailRoutePicker.StatusObserver() {
                    @Override
                    public void onRouteSessionChanged(
                            MobileDetailRoutePicker.DetailRouteSession session) {
                        if (!isDetailSessionActive(a, hostRef[0], ticket, screen)) return;
                        syncSourceTopPillLabel.run();
                        if (!loadingDetached[0]) {
                            MobileDetailRoutePicker.DepotState st =
                                    session.stateFor(session.activeDepotId());
                            if (st != null && st.searching && st.totalCount > 0) {
                                loadingState.setText(
                                        "正在「"
                                                + st.option.name
                                                + "」并发搜索《"
                                                + listing.title
                                                + "》各线路 ("
                                                + st.completedCount
                                                + "/"
                                                + st.totalCount
                                                + ")…");
                            } else if (st != null && st.configLoading) {
                                loadingState.setText("正在加载子仓「" + st.option.name + "」并拉取匹配线路…");
                            }
                        }
                    }

                    @Override
                    public void onCuratedStreamExhausted(
                            MobileDetailRoutePicker.DetailRouteSession session) {
                        if (!isDetailSessionActive(a, hostRef[0], ticket, screen)
                                || loadingDetached[0]) return;
                        loadingState.setText("您已添加的订阅源中暂未找到《" + listing.title + "》的播放资源");
                        detailsBody.removeAllViews();
                        LinearLayout ctaRow = a.row();
                        ctaRow.setGravity(Gravity.CENTER);

                        TextView pickerCta = a.text("切换子仓 / 片源", 13.5f, p.accentOnFill);
                        pickerCta.setTag("detail-empty-route-picker");
                        pickerCta.setTypeface(null, Typeface.BOLD);
                        pickerCta.setGravity(Gravity.CENTER);
                        pickerCta.setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10));
                        pickerCta.setBackground(MobileTheme.accentPillBg(a, 999));
                        MobileMotion.bindPress(pickerCta, 0.94f);
                        pickerCta.setOnClickListener(
                                v -> {
                                    if (openRoutePopoverRef[0] != null) {
                                        openRoutePopoverRef[0].run();
                                    }
                                });
                        ctaRow.addView(pickerCta, new LinearLayout.LayoutParams(-2, -2));

                        TextView searchCta =
                                a.text("全源手动搜索", 13.5f, MobileTheme.ceramicControlInk(p));
                        searchCta.setTypeface(null, Typeface.BOLD);
                        searchCta.setGravity(Gravity.CENTER);
                        searchCta.setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10));
                        searchCta.setBackground(MobileTheme.ceramicControlBg(a, 999f));
                        MobileMotion.bindPress(searchCta, 0.94f);
                        searchCta.setOnClickListener(
                                v -> MobileRootShell.openSearch(a, listing.title));
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
                        slp.leftMargin = a.dp(10);
                        ctaRow.addView(searchCta, slp);

                        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                        detailsBody.addView(ctaRow, rlp);
                    }
                };
        if (hostRef[0] != null) {
            hostRef[0].routeApplier = mainRouteApplier;
            hostRef[0].routeObserver = mainRouteObserver;
        }
        final MobileDetailRoutePicker.DetailRouteSession routeSession =
                new MobileDetailRoutePicker.DetailRouteSession(
                        a, ticket, listing, mainRouteApplier, mainRouteObserver);
        routeSessionRef[0] = routeSession;
        activeRouteSession = routeSession;
        synchronized (a.pageRequests) {
            a.pageRequests.add(
                    new java.util.concurrent.FutureTask<Void>(() -> {}, null) {
                        @Override
                        public boolean cancel(boolean mayInterruptIfRunning) {
                            if (a.fullscreenInlineReturn != null
                                    || (a.current != null && a.current.player)) {
                                routeSession.pauseBackgroundWavesForPlayback();
                            } else {
                                routeSession.cancelAll();
                            }
                            return super.cancel(mayInterruptIfRunning);
                        }
                    });
        }

        openRoutePopoverRef[0] =
                () -> {
                    if (!isDetailSessionActive(a, hostRef[0], ticket, screen)) return;
                    if (!routeSession.isAlive() && routeSession.canReviveForHost(a)) {
                        routeSession.rebindToHostGeneration(a.generation);
                    }
                    MobileDetailRoutePicker.showPopover(
                            a,
                            routeSession,
                            activeSiteRef[0],
                            activeVideoRef[0],
                            activeDetailLineIndex,
                            null);
                };

        trySameSiteRecoverRef[0] =
                () -> {
                    if (sameSiteHistoryRetried[0]
                            || openingBookmark == null
                            || !s.searchable
                            || openingBookmark.title == null
                            || openingBookmark.title.trim().isEmpty()) {
                        showUnavailableFallback.run();
                        return;
                    }
                    sameSiteHistoryRetried[0] = true;
                    ensureLoadingStateVisible(loadingState, detailsBody, loadingDetached);
                    loadingState.setText("正在从「" + s.name + "」重新匹配剧集与上次进度…");
                    a.details.execute(
                            () -> {
                                Cms.Video recovered = null;
                                try {
                                    String cleanKw =
                                            HistoryResumeMatcher.cleanSearchTitle(
                                                    openingBookmark.title);
                                    SourceEngine eng = SourceController.engine(a, s, recoverCtx);
                                    List<Cms.Video> cands =
                                            Cms.listing(eng.search(cleanKw, 1)).videos;
                                    Cms.Video bestCand = null;
                                    int bestScore = 54;
                                    if (cands != null) {
                                        String recoverSiteName = s != null ? s.name : "";
                                        for (Cms.Video cand : cands) {
                                            if (cand == null) continue;
                                            if (MobileDetailRoutePicker.isLikelyNonFeatureItem(
                                                    openingBookmark.title, cand, recoverSiteName)) {
                                                continue;
                                            }
                                            int sc =
                                                    HistoryResumeMatcher.scoreTitleMatch(
                                                            openingBookmark, cand);
                                            if (openingBookmark.id != null
                                                    && openingBookmark.id.equals(cand.id)) {
                                                sc += 20;
                                            }
                                            if (sc > bestScore) {
                                                bestScore = sc;
                                                bestCand = cand;
                                            }
                                        }
                                    }
                                    if (bestCand != null) {
                                        boolean hasInline = false;
                                        if (bestCand.lines != null) {
                                            for (Cms.Line line : bestCand.lines) {
                                                if (line != null
                                                        && line.episodes != null
                                                        && !line.episodes.isEmpty()) {
                                                    hasInline = true;
                                                    break;
                                                }
                                            }
                                        }
                                        if (hasInline) {
                                            recovered = bestCand;
                                        } else {
                                            Cms.Listing det = Cms.listing(eng.detail(bestCand.id));
                                            if (det != null && !det.videos.isEmpty()) {
                                                recovered = det.videos.get(0);
                                            }
                                        }
                                        if (recovered != null
                                                && !MobileDetailRoutePicker
                                                        .isDetailConsistentWithTarget(
                                                                openingBookmark.title,
                                                                bestCand,
                                                                recovered,
                                                                s != null ? s.name : "")) {
                                            recovered = null;
                                        }
                                        if (recovered != null) {
                                            if (Cms.Site.isGenericPlaceholderVodId(recovered.id)
                                                    && !Cms.Site.isGenericPlaceholderVodId(
                                                            bestCand.id)) {
                                                recovered.id = bestCand.id;
                                            }
                                            recovered.title =
                                                    resolveDetailDisplayTitle(
                                                            openingBookmark.title,
                                                            Cms.resolveBestTitle(
                                                                    recovered.title,
                                                                    bestCand.title),
                                                            false);
                                            if (recovered.poster == null
                                                    || recovered.poster.trim().isEmpty()) {
                                                recovered.poster =
                                                        bestCand.poster != null
                                                                        && !bestCand.poster
                                                                                .trim()
                                                                                .isEmpty()
                                                                ? bestCand.poster
                                                                : openingBookmark.poster;
                                            }
                                        }
                                    }
                                } catch (Throwable ignored) {
                                    recovered = null;
                                }
                                final Cms.Video finalVideo = recovered;
                                boolean hasLines = false;
                                if (finalVideo != null && finalVideo.lines != null) {
                                    for (Cms.Line l : finalVideo.lines) {
                                        if (l != null
                                                && l.episodes != null
                                                && !l.episodes.isEmpty()) {
                                            hasLines = true;
                                            break;
                                        }
                                    }
                                }
                                final boolean readyPlayable = hasLines;
                                a.ui.post(
                                        () -> {
                                            if (a.isFinishing()
                                                    || a.current != screen
                                                    || ticket != a.generation
                                                    || !recoverCtx.matches(
                                                            a.config,
                                                            a.privateMode,
                                                            a.engineEpoch)) {
                                                return;
                                            }
                                            if (readyPlayable) {
                                                WatchHistory.Entry rebound =
                                                        WatchHistory.cloneEntry(openingBookmark);
                                                if (rebound != null) {
                                                    if (!Cms.Site.isGenericPlaceholderVodId(
                                                            finalVideo.id)) {
                                                        rebound.id = finalVideo.id;
                                                    }
                                                    if (Cms.Site.looksLikeNetdiskShareId(
                                                            finalVideo.id)) {
                                                        rebound.shareUrl = finalVideo.id.trim();
                                                    }
                                                    if (!a.privateMode
                                                            && !Cms.Site.isGenericPlaceholderVodId(
                                                                    rebound.id)
                                                            && !Objects.equals(
                                                                    openingBookmark.key(),
                                                                    rebound.key())) {
                                                        WatchHistory.enqueueUpsert(
                                                                a.historyPersistence(), rebound);
                                                        CloudSyncDialog.removeHistoryWithTombstone(
                                                                a, openingBookmark.key(), null);
                                                    }
                                                    a.historyFallbackBookmark = rebound;
                                                }
                                                try {
                                                    present.accept(finalVideo);
                                                } catch (Exception e) {
                                                    AppLog.w(
                                                            "MobileDetailScreen",
                                                            "present recovered detail failed",
                                                            e);
                                                }
                                            } else {
                                                showUnavailableFallback.run();
                                            }
                                        });
                            });
                };

        if (ready == null && MobileCuratedDiscovery.isCuratedSite(s)) {
            if (openingBookmark != null) {
                loadingState.setText("正在各订阅源并发匹配《" + listing.title + "》的续播片源…");
            }
            bgMultiSourceStarted[0] = true;
            resolveCuratedFromUserSources(
                    a,
                    listing,
                    activeSiteRef,
                    sourceTopBtn,
                    syncFavStyle,
                    playBtnWrap,
                    loadingState,
                    detailsBody,
                    present,
                    null);
        } else if (ready == null) {
            if (openingBookmark != null
                    && s.searchable
                    && Cms.Site.isGenericPlaceholderVodId(listing.id)) {
                trySameSiteRecoverRef[0].run();
            } else if (!hasPlayableLines(listing)
                    && isPlaceholderDetailTargetId(listing.id)
                    && shouldAutoResolveAlternateSourcesForEmptyDetail(s, listing, null)) {
                autoCrossSourceTriggered[0] = true;
                bgMultiSourceStarted[0] = true;
                loadingState.setVisibility(View.VISIBLE);
                loadingState.setText("当前片单无直链详情，正在从其他订阅源匹配《" + listing.title + "》…");
                resolveCuratedFromUserSources(
                        a,
                        listing,
                        activeSiteRef,
                        sourceTopBtn,
                        syncFavStyle,
                        playBtnWrap,
                        loadingState,
                        detailsBody,
                        present,
                        s != null ? s.key : null);
            } else if (hasPlayableLines(listing)) {
                // Fast-path: search/home CMS listings with inline episodes render immediately on
                // frame 1 with zero wait, then silently enrich missing synopsis in the background.
                try {
                    present.accept(listing);
                } catch (Exception e) {
                    AppLog.w("MobileDetailScreen", "present inline listing failed", e);
                }
                if (listing.description == null || listing.description.trim().isEmpty()) {
                    a.loadDetail(
                            s,
                            listing.id,
                            enriched -> {
                                if (userSelectedDetailTarget) return;
                                present.accept(enriched);
                            },
                            null);
                }
            } else {
                // Synchronous memory-cache fast-path: if prefetched or recently visited, render
                // immediately on frame 1 (0ms wait) without hopping through the thread pool.
                Cms.Video memCached = null;
                if (s != null && s.key != null && listing.id != null && !listing.id.isEmpty()) {
                    String cacheKey =
                            a.engineEpoch + ":" + s.key.length() + ":" + s.key + listing.id;
                    String rawCached = a.detailCache.get(cacheKey);
                    if (rawCached != null) {
                        try {
                            List<Cms.Video> parsed = Cms.listing(rawCached).videos;
                            if (!parsed.isEmpty() && hasPlayableLines(parsed.get(0))) {
                                memCached = parsed.get(0);
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (memCached != null) {
                    try {
                        present.accept(memCached);
                    } catch (Exception e) {
                        AppLog.w("MobileDetailScreen", "present cached detail failed", e);
                    }
                } else {
                    final boolean[] detailSettled = {false};
                    final java.util.concurrent.Future<?>[] detailReqRef = {null};
                    Runnable detailTimeoutWatchdog =
                            () -> {
                                if (detailSettled[0]
                                        || loadingDetached[0]
                                        || bgMultiSourceStarted[0]
                                        || activeSiteRef[0] != s
                                        || a.isFinishing()
                                        || a.current != screen
                                        || ticket != a.generation) {
                                    return;
                                }
                                detailSettled[0] = true;
                                if (detailReqRef[0] != null && !detailReqRef[0].isDone()) {
                                    detailReqRef[0].cancel(true);
                                }
                                attachLoadingStateInDetailsBody(
                                        loadingState, detailsBody, loadingDetached);
                                loadingState.setText("当前片源加载剧集资源响应超时，请点击重试或切换其他片源");
                                LinearLayout ctaRow = a.row();
                                ctaRow.setGravity(Gravity.CENTER);
                                ctaRow.setPadding(0, a.dp(12), 0, 0);
                                TextView retryBtn = a.text("重新加载", 13.5f, p.accentOnFill);
                                retryBtn.setTypeface(null, Typeface.BOLD);
                                retryBtn.setGravity(Gravity.CENTER);
                                retryBtn.setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10));
                                retryBtn.setBackground(MobileTheme.accentPillBg(a, 999));
                                MobileMotion.bindPress(retryBtn, 0.94f);
                                retryBtn.setOnClickListener(
                                        v -> MobileDetailScreen.show(a, s, listing, null));
                                ctaRow.addView(retryBtn, new LinearLayout.LayoutParams(-2, -2));
                                TextView switchBtn =
                                        a.text(
                                                "切换片源 / 线路",
                                                13.5f,
                                                MobileTheme.ceramicControlInk(p));
                                switchBtn.setTypeface(null, Typeface.BOLD);
                                switchBtn.setGravity(Gravity.CENTER);
                                switchBtn.setPadding(a.dp(18), a.dp(10), a.dp(18), a.dp(10));
                                switchBtn.setBackground(MobileTheme.ceramicControlBg(a, 999f));
                                MobileMotion.bindPress(switchBtn, 0.94f);
                                switchBtn.setOnClickListener(
                                        v -> {
                                            if (openRoutePopoverRef[0] != null) {
                                                openRoutePopoverRef[0].run();
                                            }
                                        });
                                LinearLayout.LayoutParams slp =
                                        new LinearLayout.LayoutParams(-2, -2);
                                slp.leftMargin = a.dp(10);
                                ctaRow.addView(switchBtn, slp);
                                detailsBody.addView(ctaRow, new LinearLayout.LayoutParams(-1, -2));
                            };
                    a.ui.postDelayed(detailTimeoutWatchdog, 18_000L);
                    detailReqRef[0] =
                            a.loadDetail(
                                    s,
                                    listing.id,
                                    loaded -> {
                                        if (detailSettled[0] || activeSiteRef[0] != s) return;
                                        detailSettled[0] = true;
                                        a.ui.removeCallbacks(detailTimeoutWatchdog);
                                        present.accept(loaded);
                                    },
                                    err -> {
                                        if (detailSettled[0] || activeSiteRef[0] != s) return;
                                        detailSettled[0] = true;
                                        a.ui.removeCallbacks(detailTimeoutWatchdog);
                                        if (a.isFinishing()
                                                || a.current != screen
                                                || ticket != a.generation
                                                || !recoverCtx.matches(
                                                        a.config, a.privateMode, a.engineEpoch)) {
                                            return;
                                        }
                                        if (openingBookmark != null
                                                && s.searchable
                                                && !sameSiteHistoryRetried[0]) {
                                            trySameSiteRecoverRef[0].run();
                                            return;
                                        }
                                        if (!autoCrossSourceTriggered[0]
                                                && shouldAutoResolveAlternateSourcesForEmptyDetail(
                                                        s, listing, err)) {
                                            autoCrossSourceTriggered[0] = true;
                                            bgMultiSourceStarted[0] = true;
                                            ensureLoadingStateVisible(
                                                    loadingState, detailsBody, loadingDetached);
                                            loadingState.setText(
                                                    "当前片单未返回播放详情，正在从其他订阅源并发匹配《"
                                                            + listing.title
                                                            + "》…");
                                            sourceTopBtn.setText("匹配线路…");
                                            srcDownIcon.setVisibility(View.VISIBLE);
                                            resolveCuratedFromUserSources(
                                                    a,
                                                    listing,
                                                    activeSiteRef,
                                                    sourceTopBtn,
                                                    syncFavStyle,
                                                    playBtnWrap,
                                                    loadingState,
                                                    detailsBody,
                                                    present,
                                                    s != null ? s.key : null);
                                            return;
                                        }
                                        ensureLoadingStateVisible(
                                                loadingState, detailsBody, loadingDetached);
                                        loadingState.setText(a.message(err));
                                    });
                }
            }
        } else {
            try {
                present.accept(ready);
            } catch (Exception e) {
                AppLog.w("MobileDetailScreen", "present detail failed", e);
            }
        }
    }

    /**
     * Resolves a curated discovery item strictly from the user's own added subscription sources
     * (matching iOS {@code _resolveCuratedFromUserSources}). Never supplies built-in streams.
     */
    static boolean sameHistoryTitle(String aTitle, String bTitle) {
        if (aTitle == null || bTitle == null) return false;
        String ca = HistoryResumeMatcher.cleanSearchTitle(aTitle);
        String cb = HistoryResumeMatcher.cleanSearchTitle(bTitle);
        return !ca.isEmpty() && ca.equalsIgnoreCase(cb);
    }

    private static void resolveCuratedFromUserSources(
            final MainActivity a,
            final Cms.Video targetVideo,
            final Cms.Site[] activeSiteRef,
            final TextView sourceTopBtn,
            final Runnable syncFavStyle,
            final LinearLayout playBtnWrap,
            final TextView loadingState,
            final LinearLayout detailsBody,
            final MainActivity.Done<Cms.Video> present) {
        resolveCuratedFromUserSources(
                a,
                targetVideo,
                activeSiteRef,
                sourceTopBtn,
                syncFavStyle,
                playBtnWrap,
                loadingState,
                detailsBody,
                present,
                null);
    }

    private static void resolveCuratedFromUserSources(
            final MainActivity a,
            final Cms.Video targetVideo,
            final Cms.Site[] activeSiteRef,
            final TextView sourceTopBtn,
            final Runnable syncFavStyle,
            final LinearLayout playBtnWrap,
            final TextView loadingState,
            final LinearLayout detailsBody,
            final MainActivity.Done<Cms.Video> present,
            final String excludeSiteKey) {
        final MobileTheme.Palette p = MobileTheme.of(a);
        MainActivity.pruneExpiredQuarantinedFinishSites();
        // Instant 0ms fast-path: return cached or background-prefetched curated match immediately.
        CuratedSourceRace.Match cachedHit =
                CuratedSourceRace.getCached(a.engineEpoch, targetVideo, a.config);
        if (cachedHit != null
                && cachedHit.site != null
                && cachedHit.video != null
                && a.available(cachedHit.site)
                && !MainActivity.QUARANTINED_FINISH_SITES.contains(cachedHit.site.key)
                && (excludeSiteKey == null || !excludeSiteKey.equals(cachedHit.site.key))
                && hasPlayableLines(cachedHit.video)) {
            activeSiteRef[0] = cachedHit.site;
            sourceTopBtn.setText(cachedHit.site.name);
            syncFavStyle.run();
            try {
                present.accept(cachedHit.video);
            } catch (Exception e) {
                AppLog.w("MobileDetailScreen", "present cached curated failed", e);
            }
            return;
        }

        final List<Cms.Site> candidates = collectCuratedSearchCandidates(a, excludeSiteKey);
        if (candidates.isEmpty()
                && (activeRouteSession == null || !activeRouteSession.hasExtraOrPendingDepots())) {
            playBtnWrap.removeAllViews();
            Button noSrcPlay = new Button(a);
            noSrcPlay.setTag("detail-play");
            noSrcPlay.setAllCaps(false);
            noSrcPlay.setSingleLine(true);
            noSrcPlay.setGravity(Gravity.CENTER);
            noSrcPlay.setTextSize(14.5f);
            noSrcPlay.setTypeface(null, Typeface.BOLD);
            noSrcPlay.setTextColor(p.accentOnFill);
            noSrcPlay.setBackground(MobileTheme.primaryActionBg(a));
            noSrcPlay.setText("暂无数据 · 请添加订阅资源");
            MobileMotion.bindPress(noSrcPlay, 0.96f);
            noSrcPlay.setOnClickListener(
                    v -> {
                        a.toast("暂无片源数据，请先添加订阅资源");
                        UiWidgets.showMobileImportDialog(a);
                    });
            int noSrcPlayH = resolveLiveMinTouchPx(a);
            noSrcPlay.setMinimumHeight(noSrcPlayH);
            noSrcPlay.setPadding(a.dp(24), 0, a.dp(24), 0);
            noSrcPlay.setMinWidth(a.dp(156));
            noSrcPlay.setMaxWidth(Math.max(a.dp(220), a.windowWidth() - a.dp(44)));
            LinearLayout.LayoutParams noSrcLp =
                    new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, noSrcPlayH);
            noSrcLp.gravity = Gravity.CENTER_HORIZONTAL;
            playBtnWrap.addView(noSrcPlay, noSrcLp);
            loadingState.setText("暂无片源数据，请先添加订阅资源后再播放《" + targetVideo.title + "》");
            return;
        }

        // Stream concurrently across ALL searchable sources (including non-changeable & >16 sites),
        // presenting the first fetched playable source immediately while discovering alternatives
        // in the background and cascading to additional sub-depots if the active depot has 0 hits.
        if (activeRouteSession != null && activeRouteSession.isAlive()) {
            activeRouteSession.startStreamingDepot(
                    activeRouteSession.activeDepotId(), true, true, excludeSiteKey);
            return;
        }

        final int ticket = a.generation;
        final List<String> queries = CuratedSourceRace.buildExpandedQueries(targetVideo.title);
        final TvSearchContext context = new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
        java.util.concurrent.Future<?> raceFuture =
                RequestScope.submit(
                        a.raceCoord,
                        () -> {
                            a.beginBackgroundRace();
                            CuratedSourceRace.Match match;
                            try {
                                match =
                                        CuratedSourceRace.find(
                                                candidates,
                                                a.details,
                                                candidate ->
                                                        matchPlayable(
                                                                a,
                                                                context,
                                                                candidate,
                                                                queries,
                                                                targetVideo),
                                                14_000);
                            } finally {
                                a.endBackgroundRace();
                            }
                            if (match != null) {
                                CuratedSourceRace.putCached(
                                        context.engineEpoch, targetVideo, match);
                            }
                            final Cms.Site finalSite = match == null ? null : match.site;
                            final Cms.Video finalVideo = match == null ? null : match.video;
                            a.ui.post(
                                    () -> {
                                        if (a.isFinishing()
                                                || ticket != a.generation
                                                || !context.matches(
                                                        a.config, a.privateMode, a.engineEpoch))
                                            return;
                                        if (finalSite != null && finalVideo != null) {
                                            activeSiteRef[0] = finalSite;
                                            sourceTopBtn.setText(finalSite.name);
                                            syncFavStyle.run();
                                            try {
                                                present.accept(finalVideo);
                                            } catch (Exception e) {
                                                AppLog.w(
                                                        "MobileDetailScreen",
                                                        "present curated failed",
                                                        e);
                                            }
                                            return;
                                        }
                                        loadingState.setText(
                                                "您已添加的订阅源中暂未找到《" + targetVideo.title + "》的播放资源");
                                        TextView searchCta =
                                                a.text("全源手动搜索", 13.5f, p.accentOnFill);
                                        searchCta.setTypeface(null, Typeface.BOLD);
                                        searchCta.setGravity(Gravity.CENTER);
                                        searchCta.setPadding(
                                                a.dp(20), a.dp(10), a.dp(20), a.dp(10));
                                        searchCta.setBackground(MobileTheme.accentPillBg(a, 999));
                                        MobileMotion.bindPress(searchCta, 0.94f);
                                        searchCta.setOnClickListener(
                                                v ->
                                                        MobileRootShell.openSearch(
                                                                a, targetVideo.title));
                                        LinearLayout.LayoutParams lp =
                                                new LinearLayout.LayoutParams(-2, -2);
                                        lp.gravity = Gravity.CENTER_HORIZONTAL;
                                        detailsBody.addView(searchCta, lp);
                                    });
                        });
        synchronized (a.pageRequests) {
            a.pageRequests.add(raceFuture);
        }
    }

    private static final java.util.concurrent.ExecutorService CURATED_PREFETCH_EXEC =
            java.util.concurrent.Executors.newFixedThreadPool(
                    2,
                    r -> {
                        Thread t = new Thread(r, "curated-prefetch");
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY);
                        return t;
                    });

    private static List<Cms.Site> collectCuratedSearchCandidates(MainActivity a) {
        return collectCuratedSearchCandidates(a, null);
    }

    private static List<Cms.Site> collectCuratedSearchCandidates(
            MainActivity a, String excludeSiteKey) {
        if (a == null || a.config == null || a.config.sites == null) {
            return java.util.Collections.emptyList();
        }
        return MobileDetailRoutePicker.collectAvailableCandidatesFromConfig(
                a, a.config, excludeSiteKey);
    }

    /**
     * Silently pre-resolves the top visible curated gallery cards in the background so tapping a
     * superhero/curated card hits the in-memory match cache in 0ms.
     */
    static void prefetchCuratedItems(
            final MainActivity a, final List<Cms.Video> items, int maxItems) {
        if (a == null
                || a.privateMode
                || a.isFinishing()
                || items == null
                || items.isEmpty()
                || a.config == null) {
            return;
        }
        final List<Cms.Site> rawCandidates = collectCuratedSearchCandidates(a);
        if (rawCandidates.isEmpty()) return;
        boolean quarkReady = false;
        try {
            quarkReady = AccountPanel.isDriveLoggedIn(a, NetdiskStore.DRIVE_QUARK);
        } catch (Throwable ignored) {
        }
        final List<Cms.Site> candidates = new ArrayList<>(rawCandidates.size());
        for (Cms.Site cand : rawCandidates) {
            if (!quarkReady && MobileDetailRoutePicker.isLikelyNetdiskSource(cand)) continue;
            candidates.add(cand);
        }
        if (candidates.isEmpty()) return;
        final List<Cms.Site> topSites = candidates.subList(0, Math.min(8, candidates.size()));
        final TvSearchContext context = new TvSearchContext(a.config, a.privateMode, a.engineEpoch);
        final int count = Math.min(Math.max(1, maxItems), items.size());
        final List<Cms.Video> toWarm = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            Cms.Video v = items.get(i);
            if (v == null || v.title == null || v.title.trim().isEmpty()) continue;
            if (CuratedSourceRace.getCached(context.engineEpoch, v, a.config) != null) {
                continue;
            }
            toWarm.add(v);
        }
        if (toWarm.isEmpty()) return;
        for (final Cms.Video item : toWarm) {
            final List<String> queries = CuratedSourceRace.buildSearchQueries(item.title);
            CURATED_PREFETCH_EXEC.execute(
                    () -> {
                        if (a.isFinishing() || !context.matchesSession(a.config, a.privateMode)) {
                            return;
                        }
                        if (CuratedSourceRace.getCached(context.engineEpoch, item, a.config)
                                != null) {
                            return;
                        }
                        a.beginBackgroundRace();
                        try {
                            CuratedSourceRace.Match hit =
                                    CuratedSourceRace.find(
                                            topSites,
                                            a.details,
                                            cand -> matchPlayable(a, context, cand, queries, item),
                                            4500);
                            if (hit != null && context.matchesSession(a.config, a.privateMode)) {
                                CuratedSourceRace.putCached(context.engineEpoch, item, hit);
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            a.endBackgroundRace();
                        }
                    });
        }
    }

    static boolean isPlaceholderEpisodeUrl(String rawUrl) {
        if (rawUrl == null) return true;
        String t = rawUrl.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty()
                || "no_data".equals(t)
                || "nodata".equals(t)
                || "none".equals(t)
                || "null".equals(t)
                || "undefined".equals(t)
                || "#".equals(t);
    }

    static boolean isPlaceholderDetailTargetId(String id) {
        if (id == null) return true;
        String t = id.trim().toLowerCase(Locale.ROOT);
        return t.isEmpty()
                || "no_data".equals(t)
                || "nodata".equals(t)
                || "none".equals(t)
                || "null".equals(t)
                || "undefined".equals(t)
                || "empty".equals(t)
                || "#".equals(t)
                || "msearch".equals(t)
                || "msearch:".equals(t)
                || "search:".equals(t);
    }

    /**
     * Pure-JVM classifier identifying catalog / playlist ("片单" / 豆瓣 / 榜单 / 推荐) sites that list
     * titles on Home without serving playable video streams in {@code detailContent}.
     */
    static boolean isPlaylistOrCatalogSite(Cms.Site site) {
        if (site == null) return false;
        if (MobileCuratedDiscovery.isCuratedSite(site)) return true;
        if (SourceController.isConfigOrNetdiskSite(site)
                || ConfigCenterBridge.isConfigCenterSite(site)
                || site.isNetdiskSite()
                || PersonalNetdiskLibrary.isPersonalCloudSiteKey(site.key)) {
            return false;
        }
        String api = site.api == null ? "" : site.api.trim().toLowerCase(Locale.ROOT);
        if (api.startsWith(MobileEmbyLibrary.PREFIX) || api.startsWith(AlistEngine.PREFIX)) {
            return false;
        }
        String key = site.key == null ? "" : site.key.trim().toLowerCase(Locale.ROOT);
        String name = site.name == null ? "" : site.name.trim().toLowerCase(Locale.ROOT);
        String merged = api + " " + key + " " + name;
        if (merged.contains("csp_douban")
                || merged.contains("csp_doudou")
                || merged.contains("csp_home")
                || merged.contains("csp_tmdb")
                || merged.contains("csp_bangumi")
                || merged.contains("douban")
                || merged.contains("豆瓣")
                || merged.contains("片单")
                || merged.contains("影单")
                || merged.contains("热播榜")
                || merged.contains("排行榜")
                || merged.contains("影视榜")
                || merged.contains("榜单")
                || merged.contains("新片榜")
                || merged.contains("推荐榜")
                || merged.contains("豆豆")
                || merged.contains("选片")) {
            return true;
        }
        return !site.searchable
                && (merged.contains("推荐")
                        || merged.contains("首页")
                        || merged.contains("tmdb")
                        || merged.contains("imdb")
                        || merged.contains("hot")
                        || merged.contains("top"));
    }

    static boolean isEmptyDetailFallbackError(Throwable err, Cms.Site site) {
        if (err == null) return false;
        Throwable cur = err;
        for (int depth = 0; cur != null && depth < 6; depth++) {
            if (cur instanceof InterruptedException) return false;
            String msg = cur.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (msg.contains("来源没有返回影片详情")
                        || msg.contains("没有返回影片详情")
                        || msg.contains("没有影片返回")
                        || msg.contains("来源没有返回 JSON list")
                        || msg.contains("JS 来源未返回数据")
                        || msg.contains("来源没有返回 JSON")
                        || msg.contains("暂无影片详情")
                        || lower.contains("empty detail")
                        || lower.contains("no_data")) {
                    return true;
                }
            }
            if (cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return isPlaylistOrCatalogSite(site);
    }

    /**
     * Pure-JVM decision determining whether an empty/missing detail response (e.g. tapping a title
     * on a 片单 / 豆瓣 / 榜单 site whose {@code detailContent} returns {@code {"list":[]}} or metadata
     * without playable streams) should automatically resolve playable routes across the user's
     * other subscriptions instead of dead-ending with "来源没有返回影片详情".
     */
    static boolean shouldAutoResolveAlternateSourcesForEmptyDetail(
            Cms.Site site, Cms.Video listing, Throwable err) {
        if (site == null || listing == null) return false;
        if (listing.title == null || listing.title.trim().isEmpty()) return false;
        if (SourceController.isConfigOrNetdiskSite(site)
                || ConfigCenterBridge.isConfigCenterSite(site)
                || site.isNetdiskSite()
                || PersonalNetdiskLibrary.isPersonalCloudSiteKey(site.key)) {
            return false;
        }
        String key = site.key == null ? "" : site.key.trim();
        if ("live".equals(key) || MobileDownloads.DOWNLOAD_SITE_KEY.equals(key)) return false;
        if ("qa_fixture".equals(key)
                && listing.poster != null
                && listing.poster.startsWith("fixture://")) {
            return false;
        }
        String api = site.api == null ? "" : site.api.trim().toLowerCase(Locale.ROOT);
        if (api.startsWith(MobileEmbyLibrary.PREFIX) || api.startsWith(AlistEngine.PREFIX)) {
            return false;
        }
        return isPlaylistOrCatalogSite(site)
                || isPlaceholderDetailTargetId(listing.id)
                || isEmptyDetailFallbackError(err, site);
    }

    static boolean hasPlayableLines(Cms.Video video) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return false;
        for (Cms.Line line : video.lines) {
            if (line == null || line.episodes == null || line.episodes.isEmpty()) continue;
            for (Cms.Episode ep : line.episodes) {
                if (ep != null && !isPlaceholderEpisodeUrl(ep.url)) {
                    return true;
                }
            }
        }
        return false;
    }

    static CuratedSourceRace.Match probeSiteForDetail(
            MainActivity a,
            TvSearchContext context,
            Cms.Site site,
            List<String> queries,
            Cms.Video targetVideo)
            throws Exception {
        return matchPlayable(a, context, site, queries, targetVideo);
    }

    private static CuratedSourceRace.Match matchPlayable(
            MainActivity a,
            TvSearchContext context,
            Cms.Site site,
            List<String> queries,
            Cms.Video targetVideo)
            throws Exception {
        long t0 = android.os.SystemClock.elapsedRealtime();
        boolean okOutcome = false;
        String prevExtSite = MainActivity.ACTIVE_EXTENSION_SITE_KEY.get();
        if (site != null && site.key != null) {
            MainActivity.ACTIVE_EXTENSION_SITE_KEY.set(site.key);
        }
        try {
            SourceEngine engine = SourceController.engine(a, site, context);
            final List<Cms.Video> rankedHits = new ArrayList<>();
            final List<Integer> rankedScores = new ArrayList<>();
            final java.util.Set<String> seenHitIds = new java.util.HashSet<>();
            int topScore = 0;
            String siteName = site == null ? "" : (site.name == null ? "" : site.name);
            int queryLimit = Math.min(2, queries.size());
            for (int qi = 0; qi < queryLimit; qi++) {
                String q = queries.get(qi);
                if (q == null || q.isEmpty()) continue;
                RequestScope.checkCurrent();
                List<Cms.Video> found = Cms.listing(engine.search(q, 1, site.quickSearch)).videos;
                if ((found == null || found.isEmpty()) && site.quickSearch && qi == 0) {
                    RequestScope.checkCurrent();
                    found = Cms.listing(engine.search(q, 1, false)).videos;
                }
                okOutcome = true;
                if (found != null) {
                    for (Cms.Video item : found) {
                        if (item == null) continue;
                        int value =
                                MobileDetailRoutePicker.computeDetailMatchScore(
                                        targetVideo, item, siteName);
                        if (value >= 60) {
                            String hitKey =
                                    (item.id == null ? "" : item.id)
                                            + "|"
                                            + (item.title == null ? "" : item.title);
                            if (seenHitIds.add(hitKey)) {
                                rankedHits.add(item);
                                rankedScores.add(value);
                                if (value > topScore) topScore = value;
                            }
                        }
                    }
                }
                if (topScore >= CuratedSourceRace.SCORE_HIGH + 20) break;
                if (!rankedHits.isEmpty() && qi == 0 && queries.size() > 1) {
                    break;
                }
            }
            if (rankedHits.isEmpty()) return null;

            // Sort candidate hits descending by work-aware match score so when a spider returns
            // BOTH a 2021 live-action drama and a 2026 anime with the exact same title (e.g.
            // 雪中悍刀行), we inspect the best-matching hit first and fall through if detail(id)
            // reveals an anime <-> live-action or release-year mismatch.
            List<Integer> order = new ArrayList<>(rankedHits.size());
            for (int idx = 0; idx < rankedHits.size(); idx++) order.add(idx);
            Collections.sort(
                    order, (ia, ib) -> Integer.compare(rankedScores.get(ib), rankedScores.get(ia)));

            int maxDetailAttempts = Math.min(2, order.size());
            for (int attempt = 0; attempt < maxDetailAttempts; attempt++) {
                int idx = order.get(attempt);
                Cms.Video best = rankedHits.get(idx);
                int score = rankedScores.get(idx);
                RequestScope.checkCurrent();
                Cms.Video detailed;
                if (hasPlayableLines(best)) {
                    detailed = best;
                } else {
                    String id = best.id;
                    String key =
                            context.engineEpoch + ":" + site.key.length() + ":" + site.key + id;
                    String raw = a.detailCache.get(key);
                    if (raw == null) raw = a.detailFlights.get(key, () -> engine.detail(id));
                    List<Cms.Video> result = Cms.listing(raw).videos;
                    if (result.isEmpty()) continue;
                    detailed = result.get(0);
                    RequestScope.checkCurrent();
                    if (!context.matchesSession(a.config, a.privateMode)) return null;
                    if (hasPlayableLines(detailed)) {
                        a.detailCache.put(key, raw);
                    }
                }
                for (java.util.Iterator<Cms.Line> it = detailed.lines.iterator(); it.hasNext(); )
                    if (it.next().episodes.isEmpty()) it.remove();
                if (detailed.lines.isEmpty()) continue;
                RequestScope.checkCurrent();
                if (!context.matchesSession(a.config, a.privateMode)) return null;
                if (!MobileDetailRoutePicker.isDetailConsistentWithTarget(
                        targetVideo, best, detailed, siteName)) {
                    continue;
                }
                detailed.title =
                        resolveDetailDisplayTitle(
                                targetVideo.title,
                                Cms.resolveBestTitle(detailed.title, best.title),
                                true);
                if (detailed.poster == null || detailed.poster.trim().isEmpty()) {
                    detailed.poster = targetVideo.poster;
                }
                if (isPlaceholderMeta(detailed.year) && !isPlaceholderMeta(targetVideo.year)) {
                    detailed.year = targetVideo.year;
                }
                if (isPlaceholderMeta(detailed.area) && !isPlaceholderMeta(targetVideo.area)) {
                    detailed.area = targetVideo.area;
                }
                if (isPlaceholderMeta(detailed.genre) && !isPlaceholderMeta(targetVideo.genre)) {
                    detailed.genre = targetVideo.genre;
                }
                if (isPlaceholderMeta(detailed.tag) && !isPlaceholderMeta(targetVideo.tag)) {
                    detailed.tag = targetVideo.tag;
                }
                if (MobileDetailRoutePicker.classifyWorkMediaKind(targetVideo, "")
                                == MobileDetailRoutePicker.WORK_KIND_ANIME
                        && MobileDetailRoutePicker.classifyWorkMediaKind(detailed, siteName)
                                == MobileDetailRoutePicker.WORK_KIND_UNKNOWN) {
                    detailed.tag = MobileCuratedDiscovery.CAT_ANIME;
                }
                if (detailed.actor == null || detailed.actor.trim().isEmpty()) {
                    detailed.actor = targetVideo.actor;
                }
                if ((detailed.description == null
                                || detailed.description.trim().isEmpty()
                                || looksLikeLivestreamMetaText(detailed.description))
                        && targetVideo.description != null
                        && !targetVideo.description.trim().isEmpty()) {
                    detailed.description = targetVideo.description;
                }
                if (detailed.remarks == null || detailed.remarks.trim().isEmpty()) {
                    detailed.remarks = targetVideo.remarks;
                }
                return new CuratedSourceRace.Match(site, detailed, score);
            }
            return null;
        } finally {
            if (prevExtSite == null) {
                MainActivity.ACTIVE_EXTENSION_SITE_KEY.remove();
            } else {
                MainActivity.ACTIVE_EXTENSION_SITE_KEY.set(prevExtSite);
            }
            long elapsed = android.os.SystemClock.elapsedRealtime() - t0;
            CuratedSourceRace.recordOutcome(site != null ? site.key : "", okOutcome, elapsed);
        }
    }

    private static final Pattern RESOURCE_FILE_EXT_PATTERN =
            Pattern.compile(
                    "(?i)\\.(?:mp4|mkv|avi|mov|ts|m3u8|flv|rmvb|wmv|iso|webm|mpg|mpeg|m4v)\\b");
    private static final Pattern RESOURCE_CODEC_NOISE_PATTERN =
            Pattern.compile(
                    "(?i)(?:\\b(?:2160p|1080p|720p|480p|web-dl|webrip|bluray|blu-ray|bdrip|remux|hdr10\\+?|dovi|hevc|h\\.?265|h\\.?264|x265|x264|ddp5\\.1|atmos|10bit|60fps|s\\d{1,2}e\\d{1,3})\\b"
                            + "|[\\u4e00-\\u9fa5A-Za-z0-9]+\\.[A-Za-z0-9]+\\.(?:19\\d{2}|20\\d{2}|2160p|1080p|web|blu|h265|h264)"
                            + "|全\\d+集|更新至\\d+集|第?\\d+-\\d+集|高码率|无水印|内封简繁|国粤双语|中英双字|bd中字|hd中字|tc抢先|蓝光原盘)");

    static boolean looksLikeLivestreamMetaText(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        String s = text.trim();
        return s.contains("状态：直播中")
                || s.contains("状态:直播中")
                || (s.contains("分区：") && s.contains("热度："))
                || (s.contains("分区:") && s.contains("热度:"));
    }

    private static final Pattern GENERIC_JUNK_TITLE_PATTERN =
            Pattern.compile(
                    "(?i)^(?:视频|资源|文件|合集|正片|影片|剧集|未知视频|未命名|video|movie|clip|file|episode|ep)[\\s_\\-]*\\d*$|^\\d{1,2}$");

    static boolean isGenericJunkTitle(String title) {
        if (title == null) return false;
        String t = title.trim();
        return !t.isEmpty() && GENERIC_JUNK_TITLE_PATTERN.matcher(t).matches();
    }

    /**
     * Pure-JVM detector for raw media filenames, release-group tags, episode-range spam, or
     * promo-wrapped commentary titles returned by third-party spider {@code vod_name} fields.
     */
    static boolean looksLikeResourceFilenameOrNoisyTitle(
            String candidateTitle, String cleanReference) {
        if (candidateTitle == null) return false;
        String c = candidateTitle.trim();
        if (c.isEmpty()) return false;
        if (isGenericJunkTitle(c)) return true;
        if (RESOURCE_FILE_EXT_PATTERN.matcher(c).find()) return true;
        if (RESOURCE_CODEC_NOISE_PATTERN.matcher(c).find()) return true;
        if (looksLikeLivestreamMetaText(c)) return true;
        String ref = cleanReference == null ? "" : cleanReference.trim();
        if (!ref.isEmpty() && !Cms.isPlaceholderTitle(ref) && !isGenericJunkTitle(ref)) {
            if ((c.contains("《" + ref + "》") || c.contains("【" + ref + "】"))
                    && c.length() > ref.length() + 4) {
                return true;
            }
            String coreC = MobileDetailRoutePicker.extractCoreTitleKey(c);
            String coreRef = MobileDetailRoutePicker.extractCoreTitleKey(ref);
            if (coreRef.length() >= 2
                    && coreC.contains(coreRef)
                    && c.length() >= ref.length() * 2
                    && c.length() > ref.length() + 6) {
                return true;
            }
        }
        return false;
    }

    /**
     * Pure-JVM detail title resolver that keeps authoritative curated/listing titles intact and
     * prevents raw resource filenames, codec tags, or unrelated spider {@code vod_name} values from
     * corrupting the displayed drama title on {@link MobileDetailScreen}.
     */
    static String resolveDetailDisplayTitle(
            String listingTitle, String detailTitle, boolean authoritativeListing) {
        String cleanListing = listingTitle == null ? "" : listingTitle.trim();
        String cleanDetail = detailTitle == null ? "" : detailTitle.trim();
        boolean listingBlank =
                Cms.isPlaceholderTitle(cleanListing) || isGenericJunkTitle(cleanListing);
        boolean detailBlank =
                Cms.isPlaceholderTitle(cleanDetail) || isGenericJunkTitle(cleanDetail);
        if (listingBlank) {
            return detailBlank ? Cms.resolveBestTitle(cleanDetail, cleanListing) : cleanDetail;
        }
        if (detailBlank) {
            return cleanListing;
        }
        String lk = MobileDetailRoutePicker.extractCoreTitleKey(cleanListing);
        String dk = MobileDetailRoutePicker.extractCoreTitleKey(cleanDetail);
        boolean related =
                !lk.isEmpty()
                        && !dk.isEmpty()
                        && (lk.equals(dk) || dk.contains(lk) || lk.contains(dk));
        if (!related) {
            // Completely unrelated detail title (e.g., broken spider returning a song/file name):
            // NEVER let a shorter unrelated title overwrite a clean long listing title.
            return cleanListing;
        }
        boolean detailNoisy = looksLikeResourceFilenameOrNoisyTitle(cleanDetail, cleanListing);
        boolean listingNoisy = looksLikeResourceFilenameOrNoisyTitle(cleanListing, cleanDetail);
        if (authoritativeListing) {
            if (listingNoisy && !detailNoisy) {
                return cleanDetail;
            }
            return cleanListing;
        }
        if (detailNoisy && !listingNoisy) {
            return cleanListing;
        }
        if (listingNoisy && !detailNoisy) {
            return cleanDetail;
        }
        return Cms.resolveBestTitle(cleanDetail, cleanListing);
    }

    private static final Pattern SYNOPSIS_BR_PATTERN = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern SYNOPSIS_BLOCK_END_PATTERN =
            Pattern.compile("(?i)</(?:p|div|li)\\s*>");
    private static final Pattern SYNOPSIS_TAG_PATTERN = Pattern.compile("<[^>]*>");
    private static final Pattern SYNOPSIS_SPACE_PATTERN = Pattern.compile("[ \\t\\x0B\\f]+");
    private static final Pattern SYNOPSIS_CR_PATTERN = Pattern.compile("\\r\\n|\\r");
    private static final Pattern SYNOPSIS_TRIM_LINE_PATTERN = Pattern.compile(" *\\n *");
    private static final Pattern SYNOPSIS_MULTI_NL_PATTERN = Pattern.compile("\\n{3,}");

    static String sanitizeSynopsisText(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\u00A0', ' ').replace('\u200B', ' ');
        s = SYNOPSIS_BR_PATTERN.matcher(s).replaceAll("\n");
        s = SYNOPSIS_BLOCK_END_PATTERN.matcher(s).replaceAll("\n");
        s = SYNOPSIS_TAG_PATTERN.matcher(s).replaceAll("");
        s =
                s.replace("&nbsp;", " ")
                        .replace("&amp;", "&")
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'");
        s = SYNOPSIS_SPACE_PATTERN.matcher(s).replaceAll(" ");
        s = SYNOPSIS_CR_PATTERN.matcher(s).replaceAll("\n");
        s = SYNOPSIS_TRIM_LINE_PATTERN.matcher(s).replaceAll("\n");
        return SYNOPSIS_MULTI_NL_PATTERN.matcher(s).replaceAll("\n\n").trim();
    }

    static final class DetailMetadata {
        final String year;
        final String country;
        final String category;
        final List<String> genres;
        final String remarks;

        DetailMetadata(
                String year, String country, String category, List<String> genres, String remarks) {
            this.year = year == null ? "" : year.trim();
            this.country = country == null ? "" : country.trim();
            this.category = category == null ? "" : category.trim();
            this.genres =
                    genres == null || genres.isEmpty()
                            ? Collections.<String>emptyList()
                            : Collections.unmodifiableList(new ArrayList<>(genres));
            this.remarks = remarks == null ? "" : remarks.trim();
        }

        String genresLine() {
            if (genres.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < genres.size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append(genres.get(i));
            }
            return sb.toString();
        }
    }

    static boolean isPlaceholderMeta(String raw) {
        if (raw == null) return true;
        String s = raw.trim();
        if (s.isEmpty()) return true;
        return "未知".equals(s)
                || "暂无".equals(s)
                || "内详".equals(s)
                || "其他".equals(s)
                || "其它".equals(s)
                || "null".equalsIgnoreCase(s)
                || "none".equalsIgnoreCase(s)
                || "n/a".equalsIgnoreCase(s)
                || "-".equals(s)
                || "--".equals(s);
    }

    private static String normalizeCountryToken(String raw) {
        if (isPlaceholderMeta(raw)) return "";
        String s = raw.trim();
        if ("大陆".equals(s) || "内地".equals(s) || "国产".equals(s) || "中国内地".equals(s)) {
            return "中国大陆";
        }
        if ("香港".equals(s) || "港".equals(s)) return "中国香港";
        if ("台湾".equals(s) || "台".equals(s)) return "中国台湾";
        if ("澳门".equals(s)) return "中国澳门";
        if (s.matches("[A-Za-z]{2}")) {
            return TmdbService.localizeCountryCode(s);
        }
        return s;
    }

    private static String cleanCountryString(String raw) {
        if (isPlaceholderMeta(raw)) return "";
        String[] parts = raw.split("[,/，、;；\\s]+");
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            String tok = normalizeCountryToken(part);
            if (tok.isEmpty() || !seen.add(tok)) continue;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(tok);
            if (seen.size() >= 2) break;
        }
        return sb.toString();
    }

    private static String inferCategoryLabel(
            Cms.Video v,
            String doubanCategory,
            boolean hasTmdbMeta,
            boolean tmdbIsTv,
            List<String> genres,
            int epCount) {
        if (v != null && v.id != null && !v.id.isEmpty()) {
            String curatedCat = MobileCuratedDiscovery.explicitCuratedCategoryFor(v);
            if (!isPlaceholderMeta(curatedCat)) return curatedCat;
        }
        String joinedGenre =
                (genres == null ? "" : genres.toString())
                        + " "
                        + (v == null || v.tag == null ? "" : v.tag)
                        + " "
                        + (v == null || v.genre == null ? "" : v.genre);
        if (joinedGenre.contains("动漫")
                || joinedGenre.contains("动画")
                || joinedGenre.contains("番剧")) {
            return "动漫";
        }
        if (joinedGenre.contains("纪录片") || joinedGenre.contains("纪录")) return "纪录片";
        if (joinedGenre.contains("综艺")
                || joinedGenre.contains("真人秀")
                || joinedGenre.contains("脱口秀")) {
            return "综艺";
        }
        if (joinedGenre.contains("短剧")) return "短剧";
        boolean strongTvEvidence =
                (hasTmdbMeta && tmdbIsTv)
                        || epCount > 1
                        || (v != null
                                && v.remarks != null
                                && (v.remarks.contains("集")
                                        || v.remarks.contains("更至")
                                        || v.remarks.contains("期")));
        if (!isPlaceholderMeta(doubanCategory)) {
            String dc = doubanCategory.trim();
            if (!(strongTvEvidence && "电影".equals(dc))) {
                return dc;
            }
        }
        if (v != null && v.tag != null) {
            String tag = v.tag.trim();
            if (tag.contains("剧")) return "电视剧";
            if (!strongTvEvidence && (tag.contains("电影") || tag.endsWith("片"))) return "电影";
        }
        if (hasTmdbMeta) {
            return tmdbIsTv ? "电视剧" : "电影";
        }
        if (strongTvEvidence) return "电视剧";
        if (epCount == 1) return "电影";
        return "";
    }

    /**
     * Pure-JVM metadata resolver unifying CMS, Curated, TMDB (localized ISO country codes), and
     * Douban Rexxar fields so detail pages always show Year, real Country/Region (never false
     * "未知"), Category (类别), and Genres (类型).
     */
    static DetailMetadata resolveDetailMetadata(
            Cms.Video v,
            String tmdbYear,
            String tmdbOriginCountries,
            String tmdbGenres,
            boolean hasTmdbMeta,
            boolean tmdbIsTv,
            String doubanYear,
            String doubanCountries,
            String doubanGenres,
            String doubanCategory,
            int epCount) {
        String year = "";
        for (String cand : new String[] {tmdbYear, doubanYear, v == null ? "" : v.year}) {
            if (isPlaceholderMeta(cand)) continue;
            Matcher m = Pattern.compile("((?:19|20)\\d{2})").matcher(cand);
            if (m.find()) {
                year = m.group(1);
                break;
            }
        }

        // Prefer authoritative TMDB localized countries or Douban countries whenever CMS area is
        // missing/placeholder ("未知"/"其他"); if CMS has a real country and TMDB/Douban hasn't
        // resolved yet, use the normalized CMS country immediately.
        String tmdbCountry = TmdbService.localizeOriginCountryCsv(tmdbOriginCountries, 2);
        String doubanCountry = cleanCountryString(doubanCountries);
        String cmsCountry = v == null ? "" : cleanCountryString(v.area);
        String country;
        if (!tmdbCountry.isEmpty()) {
            country = tmdbCountry;
        } else if (!doubanCountry.isEmpty()) {
            country = doubanCountry;
        } else {
            country = cmsCountry;
        }

        // Collect deduplicated genres (类型) from TMDB -> Douban -> CMS genre -> non-category tag
        java.util.Set<String> genreSet = new java.util.LinkedHashSet<>();
        String[] genreSources =
                new String[] {
                    tmdbGenres,
                    doubanGenres,
                    v == null ? "" : v.genre,
                    v == null ? "" : MobileCuratedDiscovery.genreFor(v),
                    v == null ? "" : v.tag
                };
        for (String src : genreSources) {
            if (isPlaceholderMeta(src)) continue;
            String[] tokens = src.split("[,/，、·;；|\\s]+");
            for (String rawTok : tokens) {
                String tok = rawTok == null ? "" : rawTok.trim();
                if (isPlaceholderMeta(tok)) continue;
                if (tok.equals("电影")
                        || tok.equals("电视剧")
                        || tok.equals("连续剧")
                        || tok.equals("剧集")
                        || tok.equals("国产剧")
                        || tok.equals("欧美剧")
                        || tok.equals("日韩剧")
                        || tok.equals("美剧")
                        || tok.equals("韩剧")
                        || tok.equals("日剧")
                        || tok.equals("港剧")
                        || tok.equals("台剧")
                        || tok.equals("港台剧")) {
                    continue;
                }
                if (country.contains(tok) || tok.equals(year)) continue;
                if (genreSet.add(tok) && genreSet.size() >= 3) break;
            }
            if (genreSet.size() >= 3) break;
        }
        List<String> genres = new ArrayList<>(genreSet);

        String category =
                inferCategoryLabel(v, doubanCategory, hasTmdbMeta, tmdbIsTv, genres, epCount);

        String remarks = "";
        if (v != null && !isPlaceholderMeta(v.remarks)) {
            String rem = v.remarks.trim();
            // Avoid duplicating a raw "豆瓣 8.5" remark pill when ratings bar already renders it
            if (!rem.startsWith("豆瓣 ")) {
                remarks = rem;
            }
        }
        if (remarks.isEmpty() && epCount > 1) {
            remarks = "共" + epCount + "集";
        }
        return new DetailMetadata(year, country, category, genres, remarks);
    }

    private static DetailMetadata resolveCurrentDetailMetadata(Cms.Video v, int epCount) {
        return resolveDetailMetadata(
                v,
                activeTmdbYear,
                activeTmdbOriginCountries,
                activeTmdbGenres,
                activeTmdbId > 0,
                activeTmdbIsTv,
                activeDoubanYear,
                activeDoubanCountries,
                activeDoubanGenres,
                activeDoubanCategory,
                epCount);
    }

    private static void showEpisodeSynopsisSheet(
            MainActivity a, String title, String subtitle, String rawBody, Runnable onPlay) {
        if (a == null || a.isFinishing()) return;
        MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout body = a.vertical();
        body.setPadding(a.dp(2), a.dp(2), a.dp(2), a.dp(10));
        String cleaned = sanitizeSynopsisText(rawBody);
        TextView msg = a.text(cleaned.isEmpty() ? "暂无本集简介" : cleaned, 14.5f, p.textPrimary);
        msg.setHorizontallyScrolling(false);
        msg.setMaxLines(Integer.MAX_VALUE);
        msg.setEllipsize(null);
        msg.setLineSpacing(a.dp(4.5f), 1.06f);
        msg.setTextIsSelectable(true);
        body.addView(msg, new LinearLayout.LayoutParams(-1, -2));

        final Dialog[] dlgRef = {null};
        if (onPlay != null) {
            a.gap(body, 16);
            TextView playCta = a.text("▶  立即播放本集", 14.5f, p.accentOnFill);
            playCta.setTypeface(null, Typeface.BOLD);
            playCta.setGravity(Gravity.CENTER);
            playCta.setBackground(MobileTheme.accentPillBg(a, 14));
            playCta.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12));
            MobileMotion.bindPress(playCta, 0.97f);
            playCta.setOnClickListener(
                    v -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        onPlay.run();
                    });
            body.addView(playCta, new LinearLayout.LayoutParams(-1, a.dp(46)));
        }
        dlgRef[0] =
                MobileBottomSheet.show(
                        a,
                        Cms.isPlaceholderTitle(title) ? "分集简介" : title,
                        subtitle,
                        null,
                        null,
                        body,
                        true);
    }

    private static void applyHeroPillsTheme(
            MainActivity a, LinearLayout pillsRow, boolean overDarkBackdrop) {
        if (a == null || pillsRow == null) return;
        MobileTheme.Palette p = MobileTheme.of(a);
        for (int i = 0; i < pillsRow.getChildCount(); i++) {
            View child = pillsRow.getChildAt(i);
            if (child instanceof LinearLayout) {
                LinearLayout row = (LinearLayout) child;
                for (int j = 0; j < row.getChildCount(); j++) {
                    View pillV = row.getChildAt(j);
                    if (pillV instanceof TextView) {
                        TextView tv = (TextView) pillV;
                        if (overDarkBackdrop) {
                            tv.setTextColor(0xF5FFFFFF);
                            tv.setBackground(a.bg(0x40000000, 999));
                        } else {
                            tv.setTextColor(p.textSecondary);
                            tv.setBackground(MobileTheme.subtleBg(a, 999));
                        }
                    }
                }
            } else if (child instanceof TextView && "detail-hero-genres".equals(child.getTag())) {
                TextView genreTv = (TextView) child;
                if (overDarkBackdrop) {
                    genreTv.setTextColor(0xDBFFFFFF);
                    genreTv.setShadowLayer(a.dp(6), 0, a.dp(1), 0xA0000000);
                } else {
                    genreTv.setTextColor(p.textSecondary);
                    genreTv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
                }
            }
        }
    }

    private static void populateHeroPills(
            MainActivity a, LinearLayout pillsRow, Cms.Video v, int epCount) {
        pillsRow.removeAllViews();
        pillsRow.setOrientation(LinearLayout.VERTICAL);
        DetailMetadata meta = resolveCurrentDetailMetadata(v, epCount);
        DetailPostureHost liveHost = sActiveHost.get();
        boolean overDarkBackdrop = liveHost == null || liveHost.lastHeroDarkBackdrop;
        MobileTheme.Palette p = MobileTheme.of(a);

        // Row 1: Primary editorial pills — Year · Country/Region · Category (类别) · Remarks
        List<String> primaryTags = new ArrayList<>();
        if (!meta.year.isEmpty()) primaryTags.add(meta.year);
        if (!meta.country.isEmpty()) primaryTags.add(meta.country);
        if (!meta.category.isEmpty()) primaryTags.add(meta.category);
        if (!meta.remarks.isEmpty() && primaryTags.size() < 4) {
            primaryTags.add(meta.remarks);
        }

        if (!primaryTags.isEmpty()) {
            LinearLayout row1 = a.row();
            row1.setGravity(Gravity.CENTER_VERTICAL);
            for (int i = 0; i < primaryTags.size(); i++) {
                TextView pill =
                        a.text(
                                primaryTags.get(i),
                                12f,
                                overDarkBackdrop ? 0xF5FFFFFF : p.textSecondary);
                pill.setTypeface(null, Typeface.BOLD);
                pill.setSingleLine(true);
                pill.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
                pill.setBackground(
                        overDarkBackdrop ? a.bg(0x40000000, 999) : MobileTheme.subtleBg(a, 999));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                if (i > 0) lp.leftMargin = a.dp(6);
                row1.addView(pill, lp);
            }
            pillsRow.addView(row1, new LinearLayout.LayoutParams(-2, -2));
        }

        // Row 2: Clean Genres line (类型) right below so Year, Country/Region, Category, and Genre
        // are all clearly visible without clipping or clutter
        String genreLine = meta.genresLine();
        if (!genreLine.isEmpty()) {
            TextView genreTv =
                    a.text(genreLine, 12.5f, overDarkBackdrop ? 0xDBFFFFFF : p.textSecondary);
            genreTv.setTag("detail-hero-genres");
            genreTv.setSingleLine(true);
            genreTv.setEllipsize(TextUtils.TruncateAt.END);
            if (overDarkBackdrop) {
                genreTv.setShadowLayer(a.dp(6), 0, a.dp(1), 0xA0000000);
            } else {
                genreTv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT);
            }
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-2, -2);
            glp.topMargin = primaryTags.isEmpty() ? 0 : a.dp(6);
            pillsRow.addView(genreTv, glp);
        }
    }

    private static void restoreScrollAfterLayout(MainActivity a, int savedScrollY) {
        if (a == null || a.scroll == null || savedScrollY <= 0) return;
        final View scroll = a.scroll;
        scroll.post(() -> scroll.scrollTo(0, savedScrollY));
    }

    static int resolveInitialPageForLineSwitch(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            Cms.Line candLine,
            WatchHistory.Entry remembered,
            boolean descending) {
        if (candLine == null || candLine.episodes == null || candLine.episodes.isEmpty()) {
            return 0;
        }
        if (remembered == null) return 0;
        int total = candLine.episodes.size();
        boolean fromCrossSource = site != null && !WatchHistory.matchesSite(remembered, site);
        int matchedIdx = -1;
        if (!fromCrossSource && HistoryResumeMatcher.isSameBookmarkLine(candLine, remembered)) {
            int idx = HistoryResumeMatcher.findMatchedEpisodeIndex(candLine, remembered);
            if (idx >= 0
                    && idx < total
                    && HistoryResumeMatcher.matchesBookmarkSelection(
                            candLine, candLine.episodes.get(idx), idx, remembered)) {
                matchedIdx = idx;
            }
        } else if (fromCrossSource || CrossSourceHistoryMerger.isEnabled(a)) {
            HistoryResumeMatcher.EpisodeMatch m =
                    HistoryResumeMatcher.matchEpisodeOnSpecificLine(
                            video, candLine, remembered, true);
            if (m != null && m.episode != null) {
                matchedIdx = candLine.episodes.indexOf(m.episode);
            }
        }
        if (matchedIdx < 0 || matchedIdx >= total) return 0;
        int visIdx = descending ? (total - 1 - matchedIdx) : matchedIdx;
        return Math.max(0, visIdx / 50);
    }

    static void renderMobileEpisodes(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int lineIndex,
            int page,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        if (video == null || video.lines == null || video.lines.isEmpty()) return;
        normalizeVideoLinesEpisodeOrder(video);
        final int safeLineIdx = Math.max(0, Math.min(lineIndex, video.lines.size() - 1));
        final Cms.Line line = video.lines.get(safeLineIdx);
        final int total = line.episodes.size();
        final int safePage = EpisodeSelection.boundPage(page, total);
        activeDetailLineIndex = safeLineIdx;
        activeDetailPage = safePage;

        final int savedScrollY = a.scroll != null ? a.scroll.getScrollY() : 0;
        if (a.current != null) {
            a.current.selection.select(line.name, safePage, total);
        }

        final MobileTheme.Palette p = MobileTheme.of(a);
        final boolean descending = activeVideoDescending;
        final SeasonMeta curSeason = parseSeasonMeta(video.title);
        final boolean multiEpisode = shouldShowMultiEpisodeTools(total);
        // Snapshot AI gate state & clean mode ONCE per episode-list render (P1-7: avoid O(N)
        // Ed25519
        // signature verifications across 50/200 episodes on the UI thread).
        final boolean renderAiUnlocked = !a.isTvDevice() && AiBetaGate.isUnlocked(a);
        final boolean renderScrapeDisabled = MobileSeriesScrape.isScrapeDisabled(a, site, video);
        final int renderStoredCleanMode =
                !a.isTvDevice()
                        ? (renderScrapeDisabled
                                ? 1
                                : a.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 0))
                        : 0;
        final boolean rememberedFromCrossSource =
                remembered != null && site != null && !WatchHistory.matchesSite(remembered, site);
        final boolean lineMatchesBookmark =
                remembered != null
                        && !rememberedFromCrossSource
                        && HistoryResumeMatcher.isSameBookmarkLine(line, remembered);
        final boolean hasExplicitEpisodeOnLine =
                selectedEpisodeIndex >= 0
                        && selectedEpisodeIndex < total
                        && matchesSelectedEpisodeLine(safeLineIdx, line);
        final boolean crossLineCarryOnSameSite =
                !rememberedFromCrossSource
                        && remembered != null
                        && userSelectedDetailTarget
                        && userExplicitlySwitchedLine
                        && !hasExplicitEpisodeOnLine
                        && !lineMatchesBookmark
                        && CrossSourceHistoryMerger.isEnabled(a);
        final PrimaryPlayAction renderPlayAction =
                (rememberedFromCrossSource || crossLineCarryOnSameSite)
                        ? resolveCrossSourcePlayAction(
                                a,
                                site,
                                video,
                                safeLineIdx,
                                remembered,
                                userSelectedDetailTarget,
                                line,
                                hasExplicitEpisodeOnLine ? selectedEpisodeIndex : -1,
                                awaitingExplicitReselection,
                                renderAiUnlocked,
                                renderStoredCleanMode)
                        : resolvePrimaryPlayAction(
                                video,
                                safeLineIdx,
                                remembered,
                                userSelectedDetailTarget,
                                line,
                                hasExplicitEpisodeOnLine
                                        ? selectedEpisodeIndex
                                        : (lineMatchesBookmark
                                                ? HistoryResumeMatcher.findMatchedEpisodeIndex(
                                                        line, remembered)
                                                : 0),
                                awaitingExplicitReselection,
                                renderAiUnlocked,
                                renderStoredCleanMode);

        int activeEpIdx = renderPlayAction.requiresReselection ? -1 : 0;
        if (hasExplicitEpisodeOnLine) {
            activeEpIdx = selectedEpisodeIndex;
        } else if (!renderPlayAction.requiresReselection && renderPlayAction.line == line) {
            activeEpIdx = Math.max(0, Math.min(renderPlayAction.episodeIndex, total - 1));
        } else if (lineMatchesBookmark && !renderPlayAction.requiresReselection) {
            activeEpIdx = HistoryResumeMatcher.findMatchedEpisodeIndex(line, remembered);
        }
        final int renderedActiveEpIdx = activeEpIdx;

        // Update HarmonyOS Unified Route Deck, Primary Play Button & Hero Download Button
        if (a.root != null) {
            View ratingSiteBadge = a.root.findViewWithTag("detail-rating-site-badge");
            if (ratingSiteBadge != null) {
                ratingSiteBadge.setVisibility(View.GONE);
            }
            View playBtnView = a.root.findViewWithTag("detail-play");
            if (playBtnView instanceof Button && !line.episodes.isEmpty()) {
                bindPrimaryPlayButton(
                        a,
                        site,
                        video,
                        (Button) playBtnView,
                        renderPlayAction,
                        rememberedFromCrossSource);
            }
            View topSourceLabelView = a.root.findViewWithTag("detail-source-picker");
            View topSourceChevron = a.root.findViewWithTag("detail-source-chevron");
            View topSourceClickTarget = a.root.findViewWithTag("detail-source-pill");
            if (topSourceClickTarget == null) topSourceClickTarget = topSourceLabelView;
            int discoveredSrcCount =
                    activeRouteSession == null
                            ? 0
                            : activeRouteSession.totalMatchedSourcesAllDepots();
            if (topSourceLabelView instanceof TextView) {
                String lbl =
                        (line.name == null || line.name.trim().isEmpty())
                                ? "默认线路"
                                : line.name.trim();
                ((TextView) topSourceLabelView).setText(lbl);
            }
            int discoveredDepotCount =
                    (activeRouteSession != null && activeRouteSession.depots != null)
                            ? activeRouteSession.depots.size()
                            : 0;
            View deckDepotCap = a.root.findViewWithTag("detail-route-depot-caption");
            if (deckDepotCap instanceof TextView) {
                ((TextView) deckDepotCap)
                        .setText(
                                discoveredDepotCount > 1
                                        ? ("仓库 (" + discoveredDepotCount + ")")
                                        : "仓库");
            }
            View deckDepotLbl = a.root.findViewWithTag("detail-route-depot-lbl");
            if (deckDepotLbl instanceof TextView && activeRouteSession != null) {
                MobileDetailRoutePicker.DepotState curDs =
                        activeRouteSession.stateFor(activeRouteSession.activeDepotId());
                if (curDs != null && curDs.option != null) {
                    ((TextView) deckDepotLbl).setText(curDs.option.name);
                }
            }
            View deckLineCap = a.root.findViewWithTag("detail-route-line-caption");
            if (deckLineCap instanceof TextView) {
                ((TextView) deckLineCap)
                        .setText(
                                video.lines.size() > 1
                                        ? ("线路 (" + video.lines.size() + ")")
                                        : "线路");
            }
            View deckSrcCap = a.root.findViewWithTag("detail-route-source-caption");
            if (deckSrcCap instanceof TextView) {
                ((TextView) deckSrcCap)
                        .setText(
                                discoveredSrcCount > 1
                                        ? ("片源 (" + discoveredSrcCount + ")")
                                        : "片源");
            }
            View deckSrcLbl = a.root.findViewWithTag("detail-inline-switch-lbl");
            if (deckSrcLbl instanceof TextView && site != null) {
                ((TextView) deckSrcLbl)
                        .setText(
                                MobileCuratedDiscovery.isCuratedSite(site)
                                        ? "选择片源"
                                        : MobileDetailRoutePicker.cleanSiteDisplayName(site.name));
            }
            if (topSourceChevron != null) {
                topSourceChevron.setVisibility(View.VISIBLE);
            }
            if (topSourceClickTarget != null) {
                topSourceClickTarget.setOnClickListener(
                        v ->
                                showCurrentSourceLineSheet(
                                        a,
                                        site,
                                        video,
                                        safeLineIdx,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels));
            }
            final boolean preselectDownload = !renderPlayAction.requiresReselection;
            Cms.Episode pickEp = null;
            int pickIdx = -1;
            if (preselectDownload) {
                if (hasExplicitEpisodeOnLine) {
                    pickIdx = selectedEpisodeIndex;
                    pickEp = line.episodes.get(selectedEpisodeIndex);
                } else if (renderPlayAction.line == line
                        && renderPlayAction.episode != null
                        && renderPlayAction.episodeIndex >= 0
                        && renderPlayAction.episodeIndex < line.episodes.size()) {
                    pickIdx = renderPlayAction.episodeIndex;
                    pickEp = renderPlayAction.episode;
                } else if (lineMatchesBookmark) {
                    int matchedIdx = HistoryResumeMatcher.findMatchedEpisodeIndex(line, remembered);
                    if (matchedIdx >= 0 && matchedIdx < line.episodes.size()) {
                        pickIdx = matchedIdx;
                        pickEp = line.episodes.get(matchedIdx);
                    }
                }
            }
            bindTopDownloadButton(a, site, video, line, pickEp, pickIdx, preselectDownload);
        }

        LinearLayout bodyHost = null;
        View existingBody = panel.findViewWithTag("detail-episodes-body");
        if (existingBody instanceof LinearLayout
                && panel.findViewWithTag("ohos-detail-routes") != null) {
            bodyHost = (LinearLayout) existingBody;
            bodyHost.removeAllViews();
        }

        if (bodyHost == null) {
            panel.removeAllViews();
            disableClippingCompat(panel);

            // 0. Streamlined HarmonyOS Unified Route Deck (_ohosRouteDeck):
            //    [仓库 ▾] | [片源 (N) ▾] | [线路 (M) ▾] — single unified selector card without
            //    redundant resource-name/copy header or duplicate horizontal line strip below.
            if (!video.lines.isEmpty()) {
                LinearLayout routeDeck = a.vertical();
                routeDeck.setTag("ohos-detail-routes");
                routeDeck.setBackground(detailPosterCardBg(a, 20f));

                LinearLayout selectorRow = a.row();
                selectorRow.setGravity(Gravity.CENTER_VERTICAL);

                Runnable openRoutePopover =
                        () ->
                                showLinePickerSheet(
                                        a,
                                        site,
                                        video,
                                        safeLineIdx,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels);
                Runnable openDirectLineSheet =
                        () ->
                                showCurrentSourceLineSheet(
                                        a,
                                        site,
                                        video,
                                        safeLineIdx,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels);

                int depotCount =
                        (activeRouteSession != null && activeRouteSession.depots != null)
                                ? activeRouteSession.depots.size()
                                : 0;
                MobileDetailRoutePicker.DepotState curDs =
                        activeRouteSession != null
                                ? activeRouteSession.stateFor(activeRouteSession.activeDepotId())
                                : null;
                String curDepotName =
                        (curDs != null && curDs.option != null) ? curDs.option.name : "当前仓库";
                selectorRow.addView(
                        buildOhosRouteSelectorCell(
                                a,
                                p,
                                "detail-depot-pill",
                                "detail-route-depot-caption",
                                "detail-route-depot-lbl",
                                null,
                                depotCount > 1 ? ("仓库 (" + depotCount + ")") : "仓库",
                                curDepotName,
                                openRoutePopover),
                        new LinearLayout.LayoutParams(0, -2, 1f));
                View vDiv1 = new View(a);
                vDiv1.setBackgroundColor(0x2EFFFFFF);
                selectorRow.addView(
                        vDiv1, new LinearLayout.LayoutParams(MobileTheme.hairlinePx(a), a.dp(26)));

                int matchedCount =
                        activeRouteSession == null
                                ? 0
                                : activeRouteSession.totalMatchedSourcesAllDepots();
                String srcCaption = matchedCount > 1 ? ("片源 (" + matchedCount + ")") : "片源";
                String srcValue =
                        (site != null && !MobileCuratedDiscovery.isCuratedSite(site))
                                ? MobileDetailRoutePicker.cleanSiteDisplayName(site.name)
                                : "切换片源";
                LinearLayout srcCell =
                        buildOhosRouteSelectorCell(
                                a,
                                p,
                                "detail-inline-switch-route",
                                "detail-route-source-caption",
                                "detail-inline-switch-lbl",
                                null,
                                srcCaption,
                                srcValue,
                                openRoutePopover);
                View srcLblV = srcCell.findViewWithTag("detail-inline-switch-lbl");
                if (srcLblV != null) {
                    srcLblV.setContentDescription(
                            matchedCount > 1 ? ("切换片源，共" + matchedCount + "个源") : "切换片源");
                }
                selectorRow.addView(srcCell, new LinearLayout.LayoutParams(0, -2, 1f));

                View vDiv2 = new View(a);
                vDiv2.setBackgroundColor(0x2EFFFFFF);
                selectorRow.addView(
                        vDiv2, new LinearLayout.LayoutParams(MobileTheme.hairlinePx(a), a.dp(26)));

                String lineCaption =
                        video.lines.size() > 1 ? ("线路 (" + video.lines.size() + ")") : "线路";
                String lineValue =
                        (line.name == null || line.name.trim().isEmpty())
                                ? "默认线路"
                                : line.name.trim();
                selectorRow.addView(
                        buildOhosRouteSelectorCell(
                                a,
                                p,
                                "detail-source-pill",
                                "detail-route-line-caption",
                                "detail-source-picker",
                                "detail-source-chevron",
                                lineCaption,
                                lineValue,
                                openDirectLineSheet),
                        new LinearLayout.LayoutParams(0, -2, 1f));

                routeDeck.addView(selectorRow, new LinearLayout.LayoutParams(-1, -2));
                panel.addView(routeDeck, new LinearLayout.LayoutParams(-1, -2));
            }

            bodyHost = a.vertical();
            bodyHost.setTag("detail-episodes-body");
            disableClippingCompat(bodyHost);
            LinearLayout.LayoutParams bhLp = new LinearLayout.LayoutParams(-1, -2);
            bhLp.topMargin = a.dp(14);
            panel.addView(bodyHost, bhLp);
        }

        Cms.Episode accountEp =
                a.activeLine == line && line.episodes.contains(a.activeEpisode)
                        ? a.activeEpisode
                        : hasExplicitEpisodeOnLine
                                ? line.episodes.get(selectedEpisodeIndex)
                                : line.episodes.isEmpty() ? null : line.episodes.get(0);
        if (accountEp != null && BiliPlayback.matches(site, line, accountEp)) {
            TextView account = a.text("哔哩哔哩账号", 13, p.accent);
            account.setTag("detail-bili-account");
            account.setGravity(Gravity.CENTER_VERTICAL);
            account.setPadding(a.dp(4), 0, a.dp(12), 0);
            bodyHost.addView(account, new LinearLayout.LayoutParams(-2, a.dp(44)));
            int accountPage = a.generation;
            Runnable play =
                    () -> {
                        if (a.generation != accountPage
                                || a.isFinishing()
                                || !account.isAttachedToWindow()) return;
                        a.biliGuestGeneration = accountPage;
                        a.biliGuestLine = new java.lang.ref.WeakReference<>(line);
                        handleDetailEpisodeTap(
                                a,
                                site,
                                video,
                                line,
                                accountEp,
                                line.episodes.indexOf(accountEp) + 1,
                                true);
                    };
            account.setOnClickListener(
                    view -> BiliPlayback.offer(a, site, accountEp, false, play, play, () -> {}));
        }

        final org.json.JSONObject boundWork = MobileSeriesScrape.load(a, site, video);

        // 1. Header Row: Large "选集" + Small Multi-Season Drawer + Download Icon on Left;
        //    Clean Icon-Only Toolbar on Right ([刮削] [正/倒序] [样式] [全部], zero overflowing text!)
        LinearLayout headerRow = a.row();
        headerRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout episodeHeader = a.row();
        episodeHeader.setGravity(Gravity.CENTER_VERTICAL);
        episodeHeader.setPadding(0, a.dp(2), 0, a.dp(2));
        bodyHost.addView(episodeHeader, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout leftHeadingCluster = a.row();
        leftHeadingCluster.setGravity(Gravity.CENTER_VERTICAL);

        final boolean effectiveEpisodesCollapsed = multiEpisode && episodesSectionCollapsed;
        LinearLayout episodesCollapseToggle = a.row();
        episodesCollapseToggle.setTag("detail-episodes-collapse-toggle");
        episodesCollapseToggle.setGravity(Gravity.CENTER_VERTICAL);
        if (multiEpisode) {
            episodesCollapseToggle.setContentDescription(
                    effectiveEpisodesCollapsed ? "展开选集列表" : "收起选集列表");
            MobileMotion.bindPress(episodesCollapseToggle, 0.95f);
        }

        TextView episodesHeadingTv = a.text("选集", 22.5f, DETAIL_INK_PRIMARY);
        episodesHeadingTv.setTag("detail-episodes-heading");
        episodesHeadingTv.setTypeface(null, Typeface.BOLD);
        episodesHeadingTv.setSingleLine(true);
        episodesCollapseToggle.addView(episodesHeadingTv);

        if (multiEpisode) {
            MobileIcons.IconView collapseChev =
                    MobileIcons.create(a, MobileIcons.IC_CHEVRON_DOWN, 13.5f, DETAIL_INK_SECONDARY);
            collapseChev.setStrokeWidthUnits(2.2f);
            collapseChev.setRotation(effectiveEpisodesCollapsed ? -90f : 0f);
            LinearLayout.LayoutParams ccLp =
                    new LinearLayout.LayoutParams(a.dp(13.5f), a.dp(13.5f));
            ccLp.leftMargin = a.dp(3);
            episodesCollapseToggle.addView(collapseChev, ccLp);

            if (effectiveEpisodesCollapsed) {
                TextView foldedCountTv = a.text(total + "集", 11f, DETAIL_INK_TERTIARY);
                foldedCountTv.setTypeface(null, Typeface.BOLD);
                foldedCountTv.setSingleLine(true);
                foldedCountTv.setPadding(a.dp(4), 0, 0, 0);
                episodesCollapseToggle.addView(foldedCountTv);
            }

            episodesCollapseToggle.setOnClickListener(
                    v -> {
                        episodesSectionCollapsed = !episodesSectionCollapsed;
                        if (episodesSectionCollapsed) {
                            episodeLayoutPanelOpen = false;
                        }
                        renderMobileEpisodes(
                                a,
                                site,
                                video,
                                safeLineIdx,
                                safePage,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels);
                    });
        }
        leftHeadingCluster.addView(episodesCollapseToggle);

        // Compact Multi-Season Superscript Badge right next to "选集" (shows e.g. "第2季 ▾" only,
        // opening an anchored popover bubble on tap without squeezing the download button!)
        LinearLayout seasonBtn = a.row();
        seasonBtn.setTag("detail-season-picker");
        seasonBtn.setGravity(Gravity.CENTER_VERTICAL);
        seasonBtn.setPadding(a.dp(7), a.dp(2.5f), a.dp(5.5f), a.dp(2.5f));
        seasonBtn.setBackground(detailPosterChipBg(a, true, 999f));
        MobileMotion.bindPress(seasonBtn, 0.94f);
        if (discoveredSeasons.size() > 1) {
            populateSmallSeasonDrawerButton(
                    a, p, seasonBtn, site, video, curSeason, discoveredSeasons, discoveredLabels);
            seasonBtn.setVisibility(View.VISIBLE);
        } else {
            seasonBtn.setVisibility(View.GONE);
        }
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, -2);
        sbLp.leftMargin = a.dp(6);
        leftHeadingCluster.addView(seasonBtn, sbLp);

        final int iconBtnSize = a.dp(34);
        final int iconGap = a.dp(6);

        // Download Icon Button placed directly next to "选集" (icon-only, crisp 34dp pill)
        if (!a.privateMode) {
            FrameLayout downloadIconBtn = new FrameLayout(a);
            downloadIconBtn.setTag("episodes-download");
            downloadIconBtn.setContentDescription("下载剧集");
            downloadIconBtn.setBackground(detailPosterChipBg(a, false, 999f));
            MobileIcons.IconView dlIcon =
                    MobileIcons.create(a, MobileIcons.IC_DOWNLOAD, 15.5f, DETAIL_INK_PRIMARY);
            downloadIconBtn.addView(
                    dlIcon, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
            MobileMotion.bindTactilePress(downloadIconBtn, 0.92f);
            final Cms.Episode dlEp =
                    (renderedActiveEpIdx >= 0 && renderedActiveEpIdx < line.episodes.size())
                            ? line.episodes.get(renderedActiveEpIdx)
                            : (!line.episodes.isEmpty() ? line.episodes.get(0) : null);
            final int dlEpIdx = Math.max(0, renderedActiveEpIdx);
            final String dlEpName = dlEp != null && dlEp.name != null ? dlEp.name : "";
            downloadIconBtn.setOnClickListener(
                    v -> MobileDownloads.pick(a, site, video, line, dlEp, dlEpIdx, dlEpName, true));
            LinearLayout.LayoutParams dlLp =
                    new LinearLayout.LayoutParams(iconBtnSize, iconBtnSize);
            dlLp.leftMargin = a.dp(6);
            leftHeadingCluster.addView(downloadIconBtn, dlLp);
        }

        episodeHeader.addView(leftHeadingCluster, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams toolbarLp = new LinearLayout.LayoutParams(0, -2, 1f);
        toolbarLp.leftMargin = a.dp(8);
        episodeHeader.addView(headerRow, toolbarLp);

        // Right Toolbar Icon 1: Consolidated Scrape Icon Button (moved to right toolbar!)
        boolean isOfflineFixture =
                (site != null && "qa_fixture".equals(site.key))
                        || (video.poster != null && video.poster.startsWith("fixture://"));
        if (!a.privateMode
                && !isOfflineFixture
                && site != null
                && !MobileCuratedDiscovery.isCuratedSite(site)) {
            boolean scrapeDisabledNow = MobileSeriesScrape.isScrapeDisabled(a, site, video);
            boolean scrapeBoundNow = !scrapeDisabledNow && boundWork != null;
            FrameLayout scrapeIconBtn = new FrameLayout(a);
            scrapeIconBtn.setTag(MobileSeriesScrape.key(a, site, video));
            scrapeIconBtn.setContentDescription(
                    scrapeDisabledNow ? "已禁刮削，点击设置" : (scrapeBoundNow ? "已刮削，点击校正" : "刮削作品信息"));
            scrapeIconBtn.setBackground(detailPosterChipBg(a, scrapeBoundNow, 999f));
            int scrapeTint =
                    scrapeDisabledNow
                            ? DETAIL_INK_TERTIARY
                            : (scrapeBoundNow ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
            MobileIcons.IconView scIc =
                    MobileIcons.create(a, MobileIcons.IC_SPARKLE, 15f, scrapeTint);
            scIc.setFilled(scrapeBoundNow);
            scrapeIconBtn.addView(
                    scIc, new FrameLayout.LayoutParams(a.dp(15), a.dp(15), Gravity.CENTER));
            MobileMotion.bindTactilePress(scrapeIconBtn, 0.92f);
            scrapeIconBtn.setOnClickListener(
                    anchor ->
                            MobileScrapeDialog.show(
                                    a,
                                    site,
                                    video,
                                    anchor,
                                    () -> {
                                        if (a.isFinishing()) return;
                                        if (sActiveScrapeRefreshCallback != null) {
                                            sActiveScrapeRefreshCallback.run();
                                        } else {
                                            MobileDetailScreen.show(a, site, video, video);
                                        }
                                    }));
            LinearLayout.LayoutParams scLp =
                    new LinearLayout.LayoutParams(iconBtnSize, iconBtnSize);
            if (multiEpisode) scLp.rightMargin = iconGap;
            headerRow.addView(scrapeIconBtn, scLp);
        }

        // Right Toolbar Icon 2: Sort Direction Icon (`正序` / `倒序`) — hidden on single-episode movies
        FrameLayout sortBtn = new FrameLayout(a);
        sortBtn.setTag("episodes-order");
        sortBtn.setContentDescription(descending ? "当前倒序，点击切换正序" : "当前正序，点击切换倒序");
        sortBtn.setBackground(detailPosterChipBg(a, descending, 999f));
        MobileIcons.IconView sortIcon =
                MobileIcons.create(
                        a,
                        MobileIcons.IC_SORT,
                        15f,
                        descending ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
        sortIcon.setScaleY(descending ? -1f : 1f);
        sortBtn.addView(sortIcon, new FrameLayout.LayoutParams(a.dp(15), a.dp(15), Gravity.CENTER));
        MobileMotion.bindTactilePress(sortBtn, 0.92f);
        sortBtn.setOnClickListener(
                v -> {
                    activeVideoDescending = !descending;
                    int targetEpIdx =
                            (selectedEpisodeIndex >= 0
                                            && selectedEpisodeIndex < total
                                            && matchesSelectedEpisodeLine(safeLineIdx, line))
                                    ? selectedEpisodeIndex
                                    : renderedActiveEpIdx;
                    int nextPage = 0;
                    if (targetEpIdx >= 0 && targetEpIdx < total) {
                        int visIdx =
                                activeVideoDescending ? (total - 1 - targetEpIdx) : targetEpIdx;
                        nextPage = visIdx / 50;
                    }
                    renderMobileEpisodes(
                            a,
                            site,
                            video,
                            safeLineIdx,
                            nextPage,
                            panel,
                            remembered,
                            discoveredSeasons,
                            discoveredLabels);
                });
        sortBtn.setVisibility(
                (multiEpisode && !episodesSectionCollapsed) ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams sortLp = new LinearLayout.LayoutParams(iconBtnSize, iconBtnSize);
        sortLp.rightMargin = iconGap;
        headerRow.addView(sortBtn, sortLp);

        // Right Toolbar Icon 3: Multi-Style Episode Layout Toggle Icon (剧照大卡/精致小卡/图文详列)
        final int curEpStyle =
                clampEpisodeStyle(
                        a.mobilePrefs().getInt(Prefs.DETAIL_EPISODE_STYLE, EP_STYLE_STILL));
        final int curEpCols =
                clampEpisodeColumns(a.mobilePrefs().getInt(Prefs.DETAIL_EPISODE_COLUMNS, 0));
        final int curEpFlow =
                clampEpisodeFlow(
                        a.mobilePrefs().getInt(Prefs.DETAIL_EPISODE_FLOW, EP_FLOW_HORIZONTAL));
        final int curEpRows =
                clampEpisodeRows(a.mobilePrefs().getInt(Prefs.DETAIL_EPISODE_ROWS, 1));
        int epStyleIconId =
                curEpStyle == EP_STYLE_LIST
                        ? MobileIcons.IC_LAYOUT_LIST
                        : (curEpStyle == EP_STYLE_COMPACT
                                ? MobileIcons.IC_LAYOUT_GRID
                                : MobileIcons.IC_LAYOUT_CARDS);

        FrameLayout layoutToggleBtn = new FrameLayout(a);
        layoutToggleBtn.setTag("episodes-layout-toggle");
        layoutToggleBtn.setContentDescription("切换剧集排版样式（" + episodeStyleLabel(curEpStyle) + "）");
        layoutToggleBtn.setBackground(detailPosterChipBg(a, episodeLayoutPanelOpen, 999f));
        MobileIcons.IconView layoutIc =
                MobileIcons.create(
                        a,
                        epStyleIconId,
                        15f,
                        episodeLayoutPanelOpen ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
        layoutToggleBtn.addView(
                layoutIc, new FrameLayout.LayoutParams(a.dp(15), a.dp(15), Gravity.CENTER));
        MobileMotion.bindTactilePress(layoutToggleBtn, 0.92f);
        layoutToggleBtn.setOnClickListener(
                v -> {
                    episodeLayoutPanelOpen = !episodeLayoutPanelOpen;
                    renderMobileEpisodes(
                            a,
                            site,
                            video,
                            safeLineIdx,
                            safePage,
                            panel,
                            remembered,
                            discoveredSeasons,
                            discoveredLabels);
                });
        layoutToggleBtn.setVisibility(
                (multiEpisode && !episodesSectionCollapsed) ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams layoutLp =
                new LinearLayout.LayoutParams(iconBtnSize, iconBtnSize);
        layoutLp.rightMargin = iconGap;
        headerRow.addView(layoutToggleBtn, layoutLp);

        // Right Toolbar Icon 4: All Episodes Drawer Icon — hidden on single-episode movies
        FrameLayout allGridBtn = new FrameLayout(a);
        allGridBtn.setTag("episodes-all-grid");
        allGridBtn.setContentDescription("全部剧集（共" + total + "集）");
        allGridBtn.setBackground(detailPosterChipBg(a, false, 999f));
        MobileIcons.IconView allIc =
                MobileIcons.create(a, MobileIcons.IC_EPISODES, 15f, DETAIL_INK_PRIMARY);
        allGridBtn.addView(allIc, new FrameLayout.LayoutParams(a.dp(15), a.dp(15), Gravity.CENTER));
        MobileMotion.bindTactilePress(allGridBtn, 0.92f);
        allGridBtn.setOnClickListener(
                v ->
                        showAllEpisodesDialog(
                                a,
                                site,
                                video,
                                safeLineIdx,
                                line,
                                descending,
                                renderedActiveEpIdx,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels));
        allGridBtn.setVisibility(multiEpisode ? View.VISIBLE : View.GONE);
        headerRow.addView(allGridBtn, new LinearLayout.LayoutParams(iconBtnSize, iconBtnSize));

        if (effectiveEpisodesCollapsed) {
            return;
        }

        // 1c. Media Specification Badges Strip (honors MEDIA_BADGE_ENABLED &
        // MEDIA_BADGE_SHOW_IN_CARDS)
        if (MobileMediaBadgePacks.showInCards(a)) {
            Cms.Episode sampleEp =
                    (activeEpIdx >= 0 && activeEpIdx < total)
                            ? line.episodes.get(activeEpIdx)
                            : (total > 0 ? line.episodes.get(0) : null);
            List<MediaBadges.Badge> lineSpecBadges =
                    MobileMediaBadgePacks.extractRichBadges(
                            line.name,
                            sampleEp != null ? sampleEp.name : "",
                            sampleEp != null ? sampleEp.url : "",
                            video.remarks);
            LinearLayout specStrip =
                    MobileMediaBadgePacks.createBadgeStrip(a, lineSpecBadges, null, 22, 6, true);
            if (specStrip.getChildCount() > 0) {
                HorizontalScrollView specScroll = new HorizontalScrollView(a);
                specScroll.setTag("detail-media-badges");
                specScroll.setHorizontalScrollBarEnabled(false);
                specScroll.addView(specStrip);
                LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
                sLp.topMargin = a.dp(8);
                bodyHost.addView(specScroll, sLp);
            }
        }

        // 1d. HarmonyOS 3-Row Episode Layout Customizer Panel (卡片样式 · 列数 · 横向1~4行/纵向全展)
        if (multiEpisode && episodeLayoutPanelOpen) {
            LinearLayout layoutPanel = a.vertical();
            layoutPanel.setTag("detail-episode-layout-panel");
            layoutPanel.setPadding(a.dp(12), a.dp(11), a.dp(12), a.dp(11));
            layoutPanel.setBackground(detailPosterCardBg(a, 16f));

            // Row 1: Card Style (`剧照大卡` / `精致小卡` / `图文详列`)
            LinearLayout styleRow = a.row();
            styleRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView stCap = a.text("卡片", 11.2f, DETAIL_INK_TERTIARY);
            stCap.setTypeface(null, Typeface.BOLD);
            LinearLayout.LayoutParams stCapLp = new LinearLayout.LayoutParams(a.dp(34), -2);
            styleRow.addView(stCap, stCapLp);
            int[] epStyles = {EP_STYLE_STILL, EP_STYLE_COMPACT, EP_STYLE_LIST};
            for (int si = 0; si < epStyles.length; si++) {
                final int targetStyle = epStyles[si];
                boolean active = (curEpStyle == targetStyle);
                TextView chip =
                        a.text(
                                episodeStyleLabel(targetStyle),
                                11.5f,
                                active ? p.accentOnFill : DETAIL_INK_PRIMARY);
                chip.setTag("ep-layout-style-" + targetStyle);
                chip.setTypeface(null, Typeface.BOLD);
                chip.setPadding(a.dp(11), a.dp(5), a.dp(11), a.dp(5));
                chip.setBackground(
                        active
                                ? MobileTheme.accentPillBg(a, 999f)
                                : detailPosterChipBg(a, false, 999f));
                MobileMotion.bindPress(chip, 0.96f);
                chip.setOnClickListener(
                        v -> {
                            a.mobilePrefs()
                                    .edit()
                                    .putInt(Prefs.DETAIL_EPISODE_STYLE, targetStyle)
                                    .apply();
                            renderMobileEpisodes(
                                    a,
                                    site,
                                    video,
                                    safeLineIdx,
                                    safePage,
                                    panel,
                                    remembered,
                                    discoveredSeasons,
                                    discoveredLabels);
                        });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                if (si > 0) clp.leftMargin = a.dp(6);
                styleRow.addView(chip, clp);
            }
            layoutPanel.addView(styleRow, new LinearLayout.LayoutParams(-1, -2));

            // Row 2: Flow & Rows (`横向 1~4 行` vs `纵向全展` — works across ALL 3 styles like HarmonyOS!)
            a.gap(layoutPanel, 8);
            HorizontalScrollView flowScroll = new HorizontalScrollView(a);
            flowScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout flowRow = a.row();
            flowRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView flCap = a.text("行数", 11.2f, DETAIL_INK_TERTIARY);
            flCap.setTypeface(null, Typeface.BOLD);
            flowRow.addView(flCap, new LinearLayout.LayoutParams(a.dp(34), -2));

            int[][] flowRowPresets = {
                {EP_FLOW_HORIZONTAL, 1},
                {EP_FLOW_HORIZONTAL, 2},
                {EP_FLOW_HORIZONTAL, 3},
                {EP_FLOW_HORIZONTAL, 4},
                {EP_FLOW_VERTICAL, curEpRows}
            };
            String[] flowRowLabels = {"横滑 1行", "横滑 2行", "横滑 3行", "横滑 4行", "纵向全展"};
            for (int fi = 0; fi < flowRowPresets.length; fi++) {
                final int presetFlow = flowRowPresets[fi][0];
                final int presetRows = flowRowPresets[fi][1];
                boolean active =
                        (presetFlow == EP_FLOW_VERTICAL && curEpFlow == EP_FLOW_VERTICAL)
                                || (presetFlow == EP_FLOW_HORIZONTAL
                                        && curEpFlow == EP_FLOW_HORIZONTAL
                                        && curEpRows == presetRows);
                TextView chip =
                        a.text(
                                flowRowLabels[fi],
                                11.2f,
                                active ? p.accentOnFill : DETAIL_INK_PRIMARY);
                chip.setTypeface(null, Typeface.BOLD);
                chip.setPadding(a.dp(10), a.dp(4.5f), a.dp(10), a.dp(4.5f));
                chip.setBackground(
                        active
                                ? MobileTheme.accentPillBg(a, 999f)
                                : detailPosterChipBg(a, false, 999f));
                MobileMotion.bindPress(chip, 0.96f);
                chip.setOnClickListener(
                        v -> {
                            android.content.SharedPreferences.Editor ed = a.mobilePrefs().edit();
                            ed.putInt(Prefs.DETAIL_EPISODE_FLOW, presetFlow);
                            if (presetFlow == EP_FLOW_HORIZONTAL) {
                                ed.putInt(Prefs.DETAIL_EPISODE_ROWS, presetRows);
                            }
                            ed.apply();
                            renderMobileEpisodes(
                                    a,
                                    site,
                                    video,
                                    safeLineIdx,
                                    safePage,
                                    panel,
                                    remembered,
                                    discoveredSeasons,
                                    discoveredLabels);
                        });
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                if (fi > 0) clp.leftMargin = a.dp(6);
                flowRow.addView(chip, clp);
            }
            flowScroll.addView(flowRow);
            layoutPanel.addView(flowScroll, new LinearLayout.LayoutParams(-1, -2));

            // Row 3: Per-Style Columns (shown when 纵向全展 is active)
            if (curEpFlow == EP_FLOW_VERTICAL) {
                a.gap(layoutPanel, 8);
                HorizontalScrollView colScroll = new HorizontalScrollView(a);
                colScroll.setHorizontalScrollBarEnabled(false);
                LinearLayout colRow = a.row();
                colRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView colCap = a.text("列数", 11.2f, DETAIL_INK_TERTIARY);
                colCap.setTypeface(null, Typeface.BOLD);
                colRow.addView(colCap, new LinearLayout.LayoutParams(a.dp(34), -2));

                int[] colChoices =
                        curEpStyle == EP_STYLE_COMPACT
                                ? new int[] {0, 2, 3, 4, 5, 6}
                                : new int[] {0, 1, 2, 3};
                for (int ci = 0; ci < colChoices.length; ci++) {
                    final int targetCol = colChoices[ci];
                    boolean active =
                            (curEpCols == targetCol)
                                    || (targetCol == 0
                                            && curEpStyle != EP_STYLE_COMPACT
                                            && curEpCols > 3)
                                    || (targetCol == 0
                                            && curEpStyle == EP_STYLE_COMPACT
                                            && curEpCols == 1);
                    String lbl = targetCol == 0 ? "自动" : (targetCol + "列");
                    TextView chip =
                            a.text(lbl, 11.2f, active ? p.accentOnFill : DETAIL_INK_PRIMARY);
                    chip.setTypeface(null, Typeface.BOLD);
                    chip.setPadding(a.dp(10), a.dp(4.5f), a.dp(10), a.dp(4.5f));
                    chip.setBackground(
                            active
                                    ? MobileTheme.accentPillBg(a, 999f)
                                    : detailPosterChipBg(a, false, 999f));
                    MobileMotion.bindPress(chip, 0.96f);
                    chip.setOnClickListener(
                            v -> {
                                a.mobilePrefs()
                                        .edit()
                                        .putInt(Prefs.DETAIL_EPISODE_COLUMNS, targetCol)
                                        .apply();
                                renderMobileEpisodes(
                                        a,
                                        site,
                                        video,
                                        safeLineIdx,
                                        safePage,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels);
                            });
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                    if (ci > 0) clp.leftMargin = a.dp(6);
                    colRow.addView(chip, clp);
                }
                colScroll.addView(colRow);
                layoutPanel.addView(colScroll, new LinearLayout.LayoutParams(-1, -2));
            }

            LinearLayout.LayoutParams lpLp = new LinearLayout.LayoutParams(-1, -2);
            lpLp.topMargin = a.dp(8);
            bodyHost.addView(layoutPanel, lpLp);
        }

        int start = safePage * 50;
        int end = Math.min(start + 50, total);
        final EpisodeSelectionState selectionState =
                new EpisodeSelectionState(
                        line.name,
                        line.lineId(),
                        safeLineIdx,
                        safePage,
                        descending,
                        site,
                        video,
                        panel,
                        remembered,
                        discoveredSeasons,
                        discoveredLabels,
                        renderAiUnlocked,
                        renderStoredCleanMode);
        SELECTION_STATES.put(bodyHost, selectionState);

        // 2. HarmonyOS Multi-Style Episode Matrix (`剧照大卡` / `精致小卡` / `图文详列` x 横滑1~4行 / 纵向全展)
        a.gap(bodyHost, 10);

        float detailScreenDp =
                a.windowWidth() / Math.max(1f, a.getResources().getDisplayMetrics().density);
        final int epOffset = boundWork == null ? 0 : boundWork.optInt("offset", 0);
        final View bdView = a.root != null ? a.root.findViewWithTag("detail-backdrop") : null;
        final Bitmap currentBackdropBmp =
                bdView instanceof PortraitBackdropView
                        ? ((PortraitBackdropView) bdView).getPosterBitmap()
                        : null;
        final boolean showBadgesInCards = MobileMediaBadgePacks.showInCards(a);
        final boolean isHorizontalFlow = (curEpFlow == EP_FLOW_HORIZONTAL && multiEpisode);
        final int effectiveHorizRows = Math.max(1, Math.min(curEpRows, Math.max(1, end - start)));

        if (curEpStyle == EP_STYLE_COMPACT && multiEpisode) {
            // HarmonyOS Style 1: 精致小卡 (Horizontal 1~4 Rows Strip OR Vertical 2~6 Cols Matrix)
            if (isHorizontalFlow) {
                HorizontalScrollView numScroll = new HorizontalScrollView(a);
                numScroll.setTag("detail-episodes-compact-grid");
                numScroll.setHorizontalScrollBarEnabled(false);
                int numBouncePadV =
                        computeEpisodePillBouncePadPx(
                                a.dp(48), a.getResources().getDisplayMetrics().density);
                numScroll.setPadding(a.dp(4), numBouncePadV, a.dp(4), numBouncePadV);
                disableClippingCompat(numScroll);
                selectionState.setNumScroll(numScroll);
                LinearLayout numRow = a.row();
                disableClippingCompat(numRow);
                int tileW = a.dp(92);
                for (int i = start; i < end; i += effectiveHorizRows) {
                    LinearLayout colStack = a.vertical();
                    disableClippingCompat(colStack);
                    for (int r = 0; r < effectiveHorizRows && (i + r) < end; r++) {
                        int idx = i + r;
                        final int posIdx = descending ? (total - 1 - idx) : idx;
                        final Cms.Episode ep = line.episodes.get(posIdx);
                        View tile =
                                buildHarmonyCompactEpisodeTile(
                                        a,
                                        p,
                                        site,
                                        video,
                                        line,
                                        ep,
                                        posIdx,
                                        safeLineIdx,
                                        safePage,
                                        posIdx == activeEpIdx,
                                        renderAiUnlocked,
                                        renderStoredCleanMode,
                                        selectionState);
                        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(tileW, -2);
                        if (r > 0) tlp.topMargin = a.dp(8);
                        colStack.addView(tile, tlp);
                    }
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                    if (i + effectiveHorizRows < end) clp.rightMargin = a.dp(8);
                    numRow.addView(colStack, clp);
                }
                numScroll.addView(numRow);
                bodyHost.addView(numScroll, new LinearLayout.LayoutParams(-1, -2));
            } else {
                int cols =
                        Math.max(
                                2,
                                resolveEpisodeColumns(
                                        curEpCols == 1 ? 0 : curEpCols,
                                        EP_STYLE_COMPACT,
                                        detailScreenDp - 32f));
                LinearLayout compactGrid = a.vertical();
                compactGrid.setTag("detail-episodes-compact-grid");
                for (int i = start; i < end; i += cols) {
                    LinearLayout row = a.row();
                    for (int c = 0; c < cols; c++) {
                        int idx = i + c;
                        LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1f);
                        if (c > 0) cellLp.leftMargin = a.dp(8);
                        if (idx < end) {
                            final int posIdx = descending ? (total - 1 - idx) : idx;
                            final Cms.Episode ep = line.episodes.get(posIdx);
                            row.addView(
                                    buildHarmonyCompactEpisodeTile(
                                            a,
                                            p,
                                            site,
                                            video,
                                            line,
                                            ep,
                                            posIdx,
                                            safeLineIdx,
                                            safePage,
                                            posIdx == activeEpIdx,
                                            renderAiUnlocked,
                                            renderStoredCleanMode,
                                            selectionState),
                                    cellLp);
                        } else {
                            row.addView(new View(a), cellLp);
                        }
                    }
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                    rlp.bottomMargin = a.dp(8);
                    compactGrid.addView(row, rlp);
                }
                bodyHost.addView(compactGrid, new LinearLayout.LayoutParams(-1, -2));
            }
        } else if (curEpStyle == EP_STYLE_LIST && multiEpisode) {
            // HarmonyOS Style 2: 图文详列 (Horizontal 1~4 Rows Strip OR Vertical 1~3 Cols Adaptive
            // Rows)
            if (isHorizontalFlow) {
                HorizontalScrollView hsv = new HorizontalScrollView(a);
                hsv.setTag("detail-episodes-detail-list");
                hsv.setHorizontalScrollBarEnabled(false);
                disableClippingCompat(hsv);
                selectionState.setCardScroll(hsv);
                LinearLayout colsStrip = a.row();
                disableClippingCompat(colsStrip);
                int cardW = a.dp(detailScreenDp >= 600f ? 316 : 284);
                for (int i = start; i < end; i += effectiveHorizRows) {
                    LinearLayout colStack = a.vertical();
                    for (int r = 0; r < effectiveHorizRows && (i + r) < end; r++) {
                        int idx = i + r;
                        final int posIdx = descending ? (total - 1 - idx) : idx;
                        final Cms.Episode ep = line.episodes.get(posIdx);
                        View itemView =
                                buildHarmonyDetailListEpisodeCard(
                                        a,
                                        p,
                                        site,
                                        video,
                                        line,
                                        ep,
                                        posIdx,
                                        safeLineIdx,
                                        safePage,
                                        posIdx == activeEpIdx,
                                        false,
                                        epOffset,
                                        boundWork,
                                        currentBackdropBmp,
                                        renderAiUnlocked,
                                        renderStoredCleanMode,
                                        selectionState);
                        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(cardW, -2);
                        if (r > 0) ilp.topMargin = a.dp(8);
                        colStack.addView(itemView, ilp);
                    }
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-2, -2);
                    if (i + effectiveHorizRows < end) clp.rightMargin = a.dp(10);
                    colsStrip.addView(colStack, clp);
                }
                hsv.addView(colsStrip);
                bodyHost.addView(hsv, new LinearLayout.LayoutParams(-1, -2));
            } else {
                int cols =
                        Math.min(
                                3,
                                resolveEpisodeColumns(
                                        curEpCols > 3 ? 0 : curEpCols,
                                        EP_STYLE_LIST,
                                        detailScreenDp - 32f));
                boolean stackedCell = cols >= 2;
                LinearLayout listRoot = a.vertical();
                listRoot.setTag("detail-episodes-detail-list");
                for (int i = start; i < end; i += cols) {
                    LinearLayout gridRow = a.row();
                    gridRow.setGravity(Gravity.TOP);
                    gridRow.setBaselineAligned(false);
                    for (int c = 0; c < cols; c++) {
                        int idx = i + c;
                        LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1f);
                        if (c > 0) cellLp.leftMargin = a.dp(10);
                        if (idx < end) {
                            final int posIdx = descending ? (total - 1 - idx) : idx;
                            final Cms.Episode ep = line.episodes.get(posIdx);
                            gridRow.addView(
                                    buildHarmonyDetailListEpisodeCard(
                                            a,
                                            p,
                                            site,
                                            video,
                                            line,
                                            ep,
                                            posIdx,
                                            safeLineIdx,
                                            safePage,
                                            posIdx == activeEpIdx,
                                            stackedCell,
                                            epOffset,
                                            boundWork,
                                            currentBackdropBmp,
                                            renderAiUnlocked,
                                            renderStoredCleanMode,
                                            selectionState),
                                    cellLp);
                        } else {
                            gridRow.addView(new View(a), cellLp);
                        }
                    }
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                    rlp.bottomMargin = a.dp(8);
                    listRoot.addView(gridRow, rlp);
                }
                bodyHost.addView(listRoot, new LinearLayout.LayoutParams(-1, -2));
            }
        } else {
            // HarmonyOS Style 0: 剧照大卡 (Rounded-18 Outer Glass Card · Horizontal 1~4 Rows OR
            // Vertical 1~3 Cols)
            final boolean verticalStillGrid = (curEpFlow == EP_FLOW_VERTICAL && multiEpisode);
            final int stillCols =
                    verticalStillGrid
                            ? Math.min(
                                    3,
                                    resolveEpisodeColumns(
                                            curEpCols > 3 ? 0 : curEpCols,
                                            EP_STYLE_STILL,
                                            detailScreenDp - 32f))
                            : 1;
            HorizontalScrollView cardScroll = null;
            LinearLayout cardRow = null;
            LinearLayout verticalGrid = null;
            if (verticalStillGrid) {
                verticalGrid = a.vertical();
                verticalGrid.setTag("detail-episodes-still-grid");
                bodyHost.addView(verticalGrid, new LinearLayout.LayoutParams(-1, -2));
            } else {
                cardScroll = new HorizontalScrollView(a);
                cardScroll.setTag("detail-episodes-still-scroll");
                cardScroll.setHorizontalScrollBarEnabled(false);
                disableClippingCompat(cardScroll);
                selectionState.setCardScroll(cardScroll);
                cardRow = a.row();
                disableClippingCompat(cardRow);
                cardRow.setGravity(Gravity.TOP);
                cardRow.setBaselineAligned(false);
                cardScroll.addView(cardRow);
                bodyHost.addView(cardScroll, new LinearLayout.LayoutParams(-1, -2));
            }

            int epCardWidthDp =
                    verticalStillGrid
                            ? Math.max(
                                    132,
                                    Math.round(
                                            (detailScreenDp - 32f - (stillCols - 1) * 10f)
                                                    / stillCols))
                            : (detailScreenDp >= 720f ? 264 : (detailScreenDp >= 430f ? 244 : 228));
            int epCardWidthPx = a.dp(epCardWidthDp);
            int innerStillWidthPx = Math.max(a.dp(96), epCardWidthPx - a.dp(16));
            int epCardHeightPx = Math.round(innerStillWidthPx * 9f / 16f);

            LinearLayout currentGridRow = null;
            LinearLayout currentHorizCol = null;
            int colCursor = 0;
            int horizRowCursor = 0;
            for (int i = start; i < end; i++) {
                final int posIdx = descending ? (total - 1 - i) : i;
                final Cms.Episode ep = line.episodes.get(posIdx);
                boolean isCurrent = posIdx == activeEpIdx;
                int stillEpNum = resolveEpisodeNumberForStill(ep, posIdx, epOffset, video.title);
                int shownEpNum = stillEpNum > 0 ? stillEpNum : (posIdx + 1);
                EpisodeDisplay disp =
                        parseEpisodeDisplay(
                                ep.name, shownEpNum, renderAiUnlocked, renderStoredCleanMode);
                String eBadgeText =
                        stillEpNum > 0
                                ? ("E" + String.format(Locale.US, "%02d", stillEpNum))
                                : (disp.cleanTitle != null
                                                && !disp.cleanTitle.isEmpty()
                                                && disp.cleanTitle.length() <= 4
                                        ? disp.cleanTitle
                                        : ("E" + String.format(Locale.US, "%02d", posIdx + 1)));

                LinearLayout cardWrap = a.vertical();
                cardWrap.setTag("ep-card:" + line.name + ":" + posIdx);
                cardWrap.setPadding(a.dp(8), a.dp(8), a.dp(8), a.dp(10));
                cardWrap.setBackground(detailPosterCardBg(a, 18f));
                MobileMotion.bindPress(cardWrap, 0.97f);
                final Runnable playEpisodeCard =
                        () -> {
                            awaitingExplicitReselection = false;
                            userSelectedDetailTarget = true;
                            selectedEpisodeLine = line.name == null ? "" : line.name;
                            selectedEpisodeLineId = line.lineId();
                            selectedEpisodeLineIndex = safeLineIdx;
                            selectedEpisodeIndex = posIdx;
                            activeDetailLineIndex = safeLineIdx;
                            activeDetailPage = safePage;
                            selectionState.applySelection(a, posIdx);
                            PrimaryPlayAction cardAction =
                                    resolvePrimaryPlayAction(
                                            video,
                                            safeLineIdx,
                                            remembered,
                                            true,
                                            line,
                                            posIdx,
                                            renderAiUnlocked,
                                            renderStoredCleanMode);
                            if (cardAction.resumePositionMs == 0
                                    && remembered != null
                                    && CrossSourceHistoryMerger.isEnabled(a)
                                    && !WatchHistory.matchesSite(remembered, site)) {
                                int crossPos =
                                        HistoryResumeMatcher.resolveCrossSourceEpisodeResumeMs(
                                                video, line, ep, posIdx, remembered);
                                if (crossPos > 0) {
                                    cardAction =
                                            new PrimaryPlayAction(
                                                    false,
                                                    cardAction.buttonLabel,
                                                    cardAction.line,
                                                    cardAction.episode,
                                                    cardAction.episodeIndex,
                                                    crossPos);
                                }
                            }
                            View playBtnView =
                                    a.root == null ? null : a.root.findViewWithTag("detail-play");
                            if (playBtnView instanceof Button) {
                                bindPrimaryPlayButton(
                                        a, site, video, (Button) playBtnView, cardAction);
                            }
                            bindTopDownloadButton(a, site, video, line, ep, posIdx, true);
                            a.resumeAt = cardAction.resumePositionMs;
                            if (remembered != null
                                    && !WatchHistory.matchesSite(remembered, site)
                                    && cardAction.resumePositionMs >= 5000) {
                                a.toast(
                                        "已同步跨源进度 · 从 "
                                                + PlaybackController.formatTime(
                                                        cardAction.resumePositionMs)
                                                + " 继续");
                            }
                            handleDetailEpisodeTap(a, site, video, line, ep, posIdx + 1, false);
                        };
                cardWrap.setOnClickListener(v -> playEpisodeCard.run());
                cardWrap.setOnLongClickListener(
                        v -> {
                            List<Cms.Episode> one = Collections.singletonList(ep);
                            MobileDownloads.enqueue(a, site, video, line, one);
                            return true;
                        });

                // Concentric inner 12dp radius inside 8dp outer padding -> 18..20dp outer card
                FrameLayout frame = new FrameLayout(a);
                frame.setBackground(MobileTheme.subtleBg(a, 12));
                frame.setClipToOutline(true);

                EpisodeStillCropView stillImg = new EpisodeStillCropView(a, posIdx, stillEpNum);
                frame.addView(stillImg, new FrameLayout.LayoutParams(-1, -1));
                String epStillUrl =
                        resolveEpisodeStillUrl(stillEpNum, activeTmdbEpisodes, boundWork);
                if (!epStillUrl.isEmpty()) {
                    stillImg.setCustomStillBound(true);
                    a.poster(epStillUrl, stillImg, false);
                } else if (currentBackdropBmp != null && !currentBackdropBmp.isRecycled()) {
                    stillImg.setImageBitmap(currentBackdropBmp);
                } else if (video.poster != null && !video.poster.isEmpty()) {
                    a.poster(video.poster, stillImg, false);
                }

                View cardScrim = new View(a);
                GradientDrawable scrimGd =
                        new GradientDrawable(
                                GradientDrawable.Orientation.TOP_BOTTOM,
                                new int[] {0x00000000, 0x990A0B0E});
                scrimGd.setCornerRadius(a.dp(12));
                cardScrim.setBackground(scrimGd);
                frame.addView(cardScrim, new FrameLayout.LayoutParams(-1, -1));

                boolean renderedPlaque = false;
                if (showBadgesInCards) {
                    List<MediaBadges.Badge> cardBadges =
                            MobileMediaBadgePacks.extractRichBadges(line.name, ep.name, ep.url);
                    LinearLayout cardBadgeStrip =
                            MobileMediaBadgePacks.createBadgeStrip(
                                    a, cardBadges, null, 18, 2, true);
                    if (cardBadgeStrip.getChildCount() > 0) {
                        FrameLayout.LayoutParams specLp =
                                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
                        specLp.setMargins(a.dp(7), a.dp(7), a.dp(7), a.dp(7));
                        frame.addView(cardBadgeStrip, specLp);
                        renderedPlaque = true;
                    }
                }
                if (!renderedPlaque && disp.specBadge != null && !disp.specBadge.isEmpty()) {
                    TextView specTv = a.text(disp.specBadge, 10, Color.WHITE);
                    specTv.setTypeface(null, Typeface.BOLD);
                    specTv.setPadding(a.dp(7), a.dp(2), a.dp(7), a.dp(2));
                    specTv.setBackground(a.bg(0xB30A0B0E, 6));
                    FrameLayout.LayoutParams specLp =
                            new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
                    specLp.setMargins(a.dp(7), a.dp(7), a.dp(7), a.dp(7));
                    frame.addView(specTv, specLp);
                }

                LinearLayout bottomBar = a.row();
                bottomBar.setGravity(Gravity.CENTER_VERTICAL);
                FrameLayout.LayoutParams bottomLp =
                        new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
                bottomLp.setMargins(a.dp(8), a.dp(7), a.dp(8), a.dp(7));
                frame.addView(bottomBar, bottomLp);

                LinearLayout ePill = a.row();
                ePill.setGravity(Gravity.CENTER_VERTICAL);
                ePill.setPadding(a.dp(7), a.dp(2.5f), a.dp(7), a.dp(2.5f));
                ePill.setBackground(
                        isCurrent ? MobileTheme.accentPillBg(a, 6) : a.bg(0xB00A0B0E, 6));
                MobileIcons.IconView epPlayIc =
                        MobileIcons.create(
                                a,
                                MobileIcons.IC_PLAY,
                                9.5f,
                                isCurrent ? p.accentOnFill : Color.WHITE);
                LinearLayout.LayoutParams epiLp =
                        new LinearLayout.LayoutParams(a.dp(9.5f), a.dp(9.5f));
                epiLp.rightMargin = a.dp(3);
                ePill.addView(epPlayIc, epiLp);
                TextView epTagTv =
                        a.text(eBadgeText, 10.5f, isCurrent ? p.accentOnFill : Color.WHITE);
                epTagTv.setTypeface(null, Typeface.BOLD);
                ePill.addView(epTagTv);
                bottomBar.addView(ePill);

                TextView lineLabel = a.text(line.name, 10.5f, 0xD9FFFFFF);
                lineLabel.setTypeface(null, Typeface.BOLD);
                lineLabel.setGravity(Gravity.RIGHT);
                lineLabel.setSingleLine(true);
                lineLabel.setEllipsize(TextUtils.TruncateAt.END);
                bottomBar.addView(lineLabel, new LinearLayout.LayoutParams(0, -2, 1f));

                View activeRing = new View(a);
                GradientDrawable ringGd = new GradientDrawable();
                ringGd.setColor(Color.TRANSPARENT);
                ringGd.setCornerRadius(a.dp(12));
                ringGd.setStroke(a.dp(2f), p.accent);
                activeRing.setBackground(ringGd);
                activeRing.setVisibility(isCurrent ? View.VISIBLE : View.GONE);
                frame.addView(activeRing, new FrameLayout.LayoutParams(-1, -1));

                cardWrap.addView(frame, new LinearLayout.LayoutParams(-1, epCardHeightPx));

                String yearPrefix =
                        (video.year != null && !video.year.trim().isEmpty())
                                ? video.year.trim() + " · "
                                : "";
                TextView subMetaTv = a.text("", 10.8f, DETAIL_INK_TERTIARY);
                subMetaTv.setSingleLine(true);
                subMetaTv.setEllipsize(TextUtils.TruncateAt.END);
                subMetaTv.setPadding(a.dp(2), a.dp(6), a.dp(2), 0);
                cardWrap.addView(subMetaTv);

                String fallbackHeadline =
                        !multiEpisode
                                ? disp.cleanTitle
                                : (disp.cleanTitle.startsWith("第")
                                        ? disp.cleanTitle
                                        : "第 " + shownEpNum + " 集 · " + disp.cleanTitle);
                TextView headlineTv =
                        a.text(
                                fallbackHeadline,
                                13.2f,
                                isCurrent ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
                headlineTv.setTag("ep-card-title:" + posIdx);
                headlineTv.setTypeface(null, Typeface.BOLD);
                headlineTv.setSingleLine(true);
                headlineTv.setEllipsize(TextUtils.TruncateAt.END);
                headlineTv.setPadding(a.dp(2), a.dp(2), a.dp(2), 0);
                cardWrap.addView(headlineTv);

                TextView overviewTv = a.text("", 11.2f, DETAIL_INK_SECONDARY);
                overviewTv.setTag("ep-card-overview:" + posIdx);
                overviewTv.setMaxLines(2);
                overviewTv.setEllipsize(TextUtils.TruncateAt.END);
                overviewTv.setLineSpacing(a.dp(2f), 1.0f);
                overviewTv.setPadding(a.dp(2), a.dp(3), a.dp(2), 0);
                overviewTv.setVisibility(View.GONE);
                cardWrap.addView(overviewTv);

                EpisodeCardHolder holder =
                        new EpisodeCardHolder(
                                cardWrap,
                                ePill,
                                epPlayIc,
                                epTagTv,
                                activeRing,
                                subMetaTv,
                                headlineTv,
                                overviewTv,
                                stillEpNum,
                                posIdx + 1,
                                multiEpisode,
                                ep.name,
                                yearPrefix,
                                disp.specBadge,
                                fallbackHeadline);
                holder.bindMetadata(a, video.title, activeTmdbEpisodes, boundWork);
                selectionState.cards.put(posIdx, holder);

                if (verticalStillGrid) {
                    if (colCursor == 0) {
                        currentGridRow = a.row();
                        currentGridRow.setGravity(Gravity.TOP);
                        currentGridRow.setBaselineAligned(false);
                        LinearLayout.LayoutParams grLp = new LinearLayout.LayoutParams(-1, -2);
                        grLp.bottomMargin = a.dp(10);
                        verticalGrid.addView(currentGridRow, grLp);
                    }
                    LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(0, -2, 1f);
                    if (colCursor > 0) cellLp.leftMargin = a.dp(10);
                    currentGridRow.addView(cardWrap, cellLp);
                    colCursor++;
                    if (colCursor >= stillCols) colCursor = 0;
                } else if (effectiveHorizRows > 1 && multiEpisode) {
                    if (horizRowCursor == 0) {
                        currentHorizCol = a.vertical();
                        LinearLayout.LayoutParams colLp =
                                new LinearLayout.LayoutParams(epCardWidthPx, -2);
                        colLp.rightMargin = a.dp(10);
                        cardRow.addView(currentHorizCol, colLp);
                    }
                    LinearLayout.LayoutParams stackLp = new LinearLayout.LayoutParams(-1, -2);
                    if (horizRowCursor > 0) stackLp.topMargin = a.dp(10);
                    currentHorizCol.addView(cardWrap, stackLp);
                    horizRowCursor++;
                    if (horizRowCursor >= effectiveHorizRows) horizRowCursor = 0;
                } else {
                    LinearLayout.LayoutParams cardLp =
                            new LinearLayout.LayoutParams(epCardWidthPx, -2);
                    cardLp.rightMargin = a.dp(10);
                    cardRow.addView(cardWrap, cardLp);
                }
            }
            if (verticalStillGrid && currentGridRow != null && colCursor > 0) {
                while (colCursor < stillCols) {
                    LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(0, 1, 1f);
                    spLp.leftMargin = a.dp(10);
                    currentGridRow.addView(new View(a), spLp);
                    colCursor++;
                }
            }
        }

        // 4. Range Capsules (`1 · 50`, `51 · 100` ...) when > 50 episodes
        int groupCount = (total + 49) / 50;
        if (groupCount > 1) {
            a.gap(bodyHost, 10);
            HorizontalScrollView groupScroll = new HorizontalScrollView(a);
            groupScroll.setTag("detail-episodes-group-scroll");
            groupScroll.setHorizontalScrollBarEnabled(false);
            disableClippingCompat(groupScroll);
            groupScroll.setPadding(a.dp(2), a.dp(4), a.dp(2), a.dp(4));
            LinearLayout groupRow = a.row();
            disableClippingCompat(groupRow);
            groupScroll.addView(groupRow);
            for (int g = 0; g < groupCount; g++) {
                final int targetGroup = g;
                boolean selectedGroup = g == safePage;
                int gStart = g * 50 + 1;
                int gEnd = Math.min(total, (g + 1) * 50);
                String label =
                        descending
                                ? (total - g * 50) + " · " + Math.max(1, total - gEnd + 1)
                                : gStart + " · " + gEnd;
                TextView tab =
                        a.text(label, 12.5f, selectedGroup ? p.accentOnFill : DETAIL_INK_PRIMARY);
                tab.setTypeface(null, Typeface.BOLD);
                tab.setPadding(a.dp(15), a.dp(6), a.dp(15), a.dp(6));
                tab.setBackground(
                        selectedGroup
                                ? MobileTheme.accentPillBg(a, 999f)
                                : detailPosterChipBg(a, false, 999f));
                MobileMotion.bindPress(tab, 0.94f);
                tab.setOnClickListener(
                        v ->
                                renderMobileEpisodes(
                                        a,
                                        site,
                                        video,
                                        safeLineIdx,
                                        targetGroup,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = a.dp(8);
                groupRow.addView(tab, lp);
            }
            bodyHost.addView(groupScroll, new LinearLayout.LayoutParams(-1, -2));
        }

        DetailPostureHost activeDetailHost = sActiveHost.get();
        if (activeDetailHost != null && activeDetailHost.a == a) {
            activeDetailHost.syncHorizontalStripsBleed();
        }

        if (activeEpIdx >= 0 && (activeEpIdx > 0 || lineMatchesBookmark)) {
            selectionState.scrollToEpisode(activeEpIdx, false);
        }

        restoreScrollAfterLayout(a, savedScrollY);
    }

    /**
     * HarmonyOS {@code _OhosDetailSelector} 0dp/weight=1 cell inside {@code _ohosRouteDeck}: top
     * caption + bold single-line ellipsized value + trailing down chevron. Guaranteed zero
     * horizontal text overflow regardless of site/line name length or system font scale.
     */
    private static LinearLayout buildOhosRouteSelectorCell(
            MainActivity a,
            MobileTheme.Palette p,
            String cellTag,
            String captionTag,
            String valueTag,
            String chevronTag,
            String captionText,
            String valueText,
            Runnable onClick) {
        LinearLayout cell = a.row();
        if (cellTag != null) cell.setTag(cellTag);
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setMinimumHeight(a.dp(52));
        cell.setPadding(a.dp(12), a.dp(9), a.dp(10), a.dp(9));

        LinearLayout col = a.vertical();
        TextView capTv = a.text(captionText, 11f, DETAIL_INK_TERTIARY);
        if (captionTag != null) capTv.setTag(captionTag);
        capTv.setSingleLine(true);
        capTv.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(capTv, new LinearLayout.LayoutParams(-1, -2));

        TextView valTv = a.text(valueText, 13.5f, DETAIL_INK_PRIMARY);
        if (valueTag != null) valTv.setTag(valueTag);
        valTv.setTypeface(null, Typeface.BOLD);
        valTv.setSingleLine(true);
        valTv.setEllipsize(TextUtils.TruncateAt.END);
        valTv.setPadding(0, a.dp(2.5f), 0, 0);
        col.addView(valTv, new LinearLayout.LayoutParams(-1, -2));
        cell.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

        MobileIcons.IconView chev =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_DOWN, 11.5f, DETAIL_INK_TERTIARY);
        if (chevronTag != null) chev.setTag(chevronTag);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(a.dp(11.5f), a.dp(11.5f));
        cLp.leftMargin = a.dp(4);
        cell.addView(chev, cLp);

        MobileMotion.bindTactilePress(cell, 0.96f);
        if (onClick != null) {
            cell.setOnClickListener(v -> onClick.run());
        }
        return cell;
    }

    /**
     * Direct line-switcher bottom sheet for the active source when tapping the right-hand {@code
     * [线路 (M) ▾]} segment of the HarmonyOS Route Deck, with a 1-tap header action to open the
     * multi-depot / multi-source switcher.
     */
    private static void showCurrentSourceLineSheet(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int currentLineIndex,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        if (video == null || video.lines == null || video.lines.isEmpty()) {
            showLinePickerSheet(
                    a,
                    site,
                    video,
                    currentLineIndex,
                    panel,
                    remembered,
                    discoveredSeasons,
                    discoveredLabels);
            return;
        }
        renderDirectLineBottomSheet(
                a,
                site,
                video,
                currentLineIndex,
                panel,
                remembered,
                discoveredSeasons,
                discoveredLabels);
    }

    private static void showLinePickerSheet(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int currentLineIndex,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        if (activeRouteSession != null
                && !activeRouteSession.isAlive()
                && activeRouteSession.canReviveForHost(a)) {
            activeRouteSession.rebindToHostGeneration(a.generation);
        }
        if ((activeRouteSession == null || !activeRouteSession.isAlive()) && video != null) {
            DetailPostureHost liveHost = sActiveHost.get();
            MobileDetailRoutePicker.SourceApplier fallbackApplier =
                    (liveHost != null && liveHost.a == a && liveHost.routeApplier != null)
                            ? liveHost.routeApplier
                            : (pickedSite, pickedVideo, pickedLineIdx, userInitiated) -> {
                                if (a.isFinishing() || pickedSite == null || pickedVideo == null) {
                                    return;
                                }
                                DetailPostureHost host = sActiveHost.get();
                                if (host != null && host.a == a && host.activeSiteRef != null) {
                                    host.activeSiteRef[0] = pickedSite;
                                }
                                if (host != null && host.a == a && host.activeVideoRef != null) {
                                    host.activeVideoRef[0] = pickedVideo;
                                }
                                int nextIdx =
                                        (pickedLineIdx >= 0
                                                        && pickedVideo.lines != null
                                                        && pickedLineIdx < pickedVideo.lines.size())
                                                ? pickedLineIdx
                                                : 0;
                                renderMobileEpisodes(
                                        a,
                                        pickedSite,
                                        pickedVideo,
                                        nextIdx,
                                        0,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels);
                            };
            MobileDetailRoutePicker.StatusObserver fallbackObserver =
                    (liveHost != null && liveHost.a == a) ? liveHost.routeObserver : null;
            MobileDetailRoutePicker.DetailRouteSession rebuilt =
                    new MobileDetailRoutePicker.DetailRouteSession(
                            a, a.generation, video, fallbackApplier, fallbackObserver);
            rebuilt.seedCurrentSource(site, video);
            activeRouteSession = rebuilt;
        }
        if (activeRouteSession != null && activeRouteSession.isAlive()) {
            MobileDetailRoutePicker.showPopover(
                    a,
                    activeRouteSession,
                    site,
                    video,
                    currentLineIndex,
                    (mSite, mVideo, mLine) -> {
                        if (mSite != null
                                && site != null
                                && Objects.equals(mSite.key, site.key)
                                && mVideo == video) {
                            openLineManagementSheet(
                                    a,
                                    site,
                                    video,
                                    mLine,
                                    currentLineIndex,
                                    panel,
                                    remembered,
                                    discoveredSeasons,
                                    discoveredLabels);
                        } else if (mSite != null && mVideo != null && mLine != null) {
                            PlaybackLineRules.showManageLineSheet(
                                    a, mSite, mVideo, mLine, () -> {});
                        }
                    });
            return;
        }
        renderDirectLineBottomSheet(
                a,
                site,
                video,
                currentLineIndex,
                panel,
                remembered,
                discoveredSeasons,
                discoveredLabels);
    }

    private static void renderDirectLineBottomSheet(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int currentLineIndex,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        final MobileTheme.Palette p = MobileTheme.of(a);
        final MobileBottomSheet.SheetHandle[] handleRef = {null};

        LinearLayout list = a.vertical();
        list.setPadding(0, a.dp(2), 0, a.dp(4));
        int hairlinePx = MobileTheme.hairlinePx(a);

        for (int i = 0; i < video.lines.size(); i++) {
            final int idx = i;
            final Cms.Line cand = video.lines.get(i);
            boolean active = idx == currentLineIndex;

            LinearLayout optRow = a.row();
            optRow.setGravity(Gravity.CENTER_VERTICAL);
            optRow.setMinimumHeight(a.dp(50));
            optRow.setPadding(a.dp(15), a.dp(12), a.dp(15), a.dp(12));
            if (active) {
                optRow.setBackground(MobileTheme.tonalPillBg(a, true, 14f));
                MobileMotion.bindTactilePress(optRow, 0.982f);
            } else {
                MobileSectionGroup.bindPressHighlight(optRow, p.bgPressed);
            }

            LinearLayout info = a.vertical();
            TextView lName = a.text(cand.name, 15f, active ? p.accent : p.textPrimary);
            lName.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            lName.setSingleLine(true);
            lName.setEllipsize(TextUtils.TruncateAt.END);
            info.addView(lName);

            TextView lMeta =
                    a.text("共 " + cand.episodes.size() + " 集 · " + site.name, 12f, p.textSecondary);
            lMeta.setPadding(0, a.dp(2), 0, 0);
            info.addView(lMeta);
            optRow.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

            if (active) {
                MobileIcons.IconView check =
                        MobileIcons.create(a, MobileIcons.IC_CHECK, 18f, p.accent);
                check.setStrokeWidthUnits(2.3f);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(a.dp(18), a.dp(18));
                clp.leftMargin = a.dp(12);
                optRow.addView(check, clp);
            }

            TextView manageLineBtn = a.text("管理", 12f, p.textSecondary);
            manageLineBtn.setTag("line-picker-manage:" + cand.lineId());
            manageLineBtn.setPadding(a.dp(10), a.dp(5), a.dp(10), a.dp(5));
            manageLineBtn.setBackground(MobileTheme.pillBg(a, false, 999));
            MobileMotion.bindPress(manageLineBtn, 0.92f);
            Runnable openLineManage =
                    () -> {
                        if (handleRef[0] != null) handleRef[0].dismiss();
                        openLineManagementSheet(
                                a,
                                site,
                                video,
                                cand,
                                currentLineIndex,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels);
                    };
            manageLineBtn.setOnClickListener(v -> openLineManage.run());
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-2, -2);
            mlp.leftMargin = a.dp(10);
            optRow.addView(manageLineBtn, mlp);

            optRow.setOnClickListener(
                    v -> {
                        if (handleRef[0] != null) handleRef[0].dismiss();
                        awaitingExplicitReselection = false;
                        userSelectedDetailTarget = true;
                        userExplicitlySwitchedLine = true;
                        selectedEpisodeLine = cand.name == null ? "" : cand.name;
                        selectedEpisodeLineId = cand.lineId();
                        selectedEpisodeLineIndex = idx;
                        selectedEpisodeIndex = -1;
                        a.prefs.edit().putString(Prefs.PREFERRED_LINE, cand.rawName()).apply();
                        int initSwitchPage =
                                resolveInitialPageForLineSwitch(
                                        a, site, video, cand, remembered, activeVideoDescending);
                        renderMobileEpisodes(
                                a,
                                site,
                                video,
                                idx,
                                initSwitchPage,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels);
                    });
            optRow.setOnLongClickListener(
                    v -> {
                        openLineManage.run();
                        return true;
                    });
            list.addView(optRow, new LinearLayout.LayoutParams(-1, -2));

            boolean nextActive = (i + 1) == currentLineIndex;
            if (i + 1 < video.lines.size() && !active && !nextActive) {
                View divider = new View(a);
                divider.setBackgroundColor(p.hairline);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, hairlinePx);
                dlp.leftMargin = a.dp(14);
                dlp.rightMargin = a.dp(14);
                list.addView(divider, dlp);
            }
        }

        handleRef[0] =
                MobileBottomSheet.showHandle(
                        a,
                        "切换播放线路",
                        "当前共 " + video.lines.size() + " 条可用线路",
                        video != null ? "切换片源" : "跨源搜索",
                        () -> {
                            if (handleRef[0] != null) handleRef[0].dismiss();
                            if (video != null) {
                                showLinePickerSheet(
                                        a,
                                        site,
                                        video,
                                        currentLineIndex,
                                        panel,
                                        remembered,
                                        discoveredSeasons,
                                        discoveredLabels);
                            } else {
                                a.crossSearch(Cms.searchTitle(video));
                            }
                        },
                        list,
                        true);
    }

    static String formatCompactSeasonBadgeLabel(
            SeasonMeta curMeta, Map<Integer, String> discoveredLabels) {
        String raw = null;
        if (curMeta != null) {
            if (discoveredLabels != null && curMeta.seasonNumber > 0) {
                raw = discoveredLabels.get(curMeta.seasonNumber);
            }
            if ((raw == null || raw.trim().isEmpty())
                    && curMeta.seasonLabel != null
                    && !curMeta.seasonLabel.trim().isEmpty()) {
                raw = curMeta.seasonLabel;
            }
            if ((raw == null || raw.trim().isEmpty()) && curMeta.seasonNumber > 0) {
                raw = "第" + curMeta.seasonNumber + "季";
            }
        }
        if (raw == null || raw.trim().isEmpty()) {
            return "选季";
        }
        String compact = raw.replaceAll("\\s+", "");
        int dot = compact.indexOf('·');
        if (dot > 0) compact = compact.substring(0, dot);
        return compact.length() > 6 ? compact.substring(0, 6) : compact;
    }

    private static void showSeasonPopoverBubble(
            final MainActivity a,
            final View anchorView,
            final Cms.Site site,
            final Cms.Video currentVideo,
            final SeasonMeta curSeason,
            final Map<Integer, Cms.Video> discoveredSeasons,
            final Map<Integer, String> discoveredLabels) {
        if (a == null
                || a.isFinishing()
                || discoveredSeasons == null
                || discoveredSeasons.isEmpty()) return;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final List<Integer> seasonNums = new ArrayList<>(discoveredSeasons.keySet());
        final Dialog dlg = new Dialog(a);
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = a.vertical();
        card.setTag("detail-season-popover-bubble");
        card.setPadding(a.dp(6), a.dp(6), a.dp(6), a.dp(6));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(p.isDark ? 0xF21A1F2D : 0xFAFFFFFF);
        cardBg.setCornerRadius(a.dp(15f));
        cardBg.setStroke(
                Math.max(1, MobileTheme.hairlinePx(a)), p.isDark ? 0x36FFFFFF : 0x1E0F172A);
        card.setBackground(cardBg);
        UiCompat.setElevation(card, a.dp(16));

        TextView headerTv = a.text("选择季数 · 共 " + seasonNums.size() + " 季", 11f, p.textTertiary);
        headerTv.setTypeface(null, Typeface.BOLD);
        headerTv.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        card.addView(headerTv, new LinearLayout.LayoutParams(-1, -2));

        android.widget.ScrollView listScroll = new android.widget.ScrollView(a);
        listScroll.setVerticalScrollBarEnabled(false);
        LinearLayout listCol = a.vertical();
        for (int i = 0; i < seasonNums.size(); i++) {
            final int sNum = seasonNums.get(i);
            final Cms.Video vid = discoveredSeasons.get(sNum);
            String rawLabel = discoveredLabels != null ? discoveredLabels.get(sNum) : null;
            if (rawLabel == null || rawLabel.trim().isEmpty()) {
                rawLabel = "第 " + sNum + " 季";
            }
            final boolean isSelected =
                    (vid != null && currentVideo != null && Objects.equals(vid.id, currentVideo.id))
                            || (curSeason != null && sNum == curSeason.seasonNumber);

            LinearLayout row = a.row();
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
            if (isSelected) {
                GradientDrawable selBg = new GradientDrawable();
                selBg.setColor(MobileTheme.withAlpha(p.accent, p.isDark ? 0x2E : 0x1A));
                selBg.setCornerRadius(a.dp(10f));
                row.setBackground(selBg);
            } else {
                MobileSectionGroup.bindPressHighlight(row, p.bgPressed);
            }

            LinearLayout textCol = a.vertical();
            TextView sTv = a.text(rawLabel.trim(), 13.2f, isSelected ? p.accent : p.textPrimary);
            sTv.setTypeface(null, Typeface.BOLD);
            sTv.setSingleLine(true);
            sTv.setEllipsize(TextUtils.TruncateAt.END);
            textCol.addView(sTv);

            String rem = (vid != null && vid.remarks != null) ? vid.remarks.trim() : "";
            if (!rem.isEmpty()) {
                TextView remTv = a.text(rem, 10.6f, p.textSecondary);
                remTv.setSingleLine(true);
                remTv.setEllipsize(TextUtils.TruncateAt.END);
                remTv.setPadding(0, a.dp(1), 0, 0);
                textCol.addView(remTv);
            }
            row.addView(textCol, new LinearLayout.LayoutParams(0, -2, 1f));

            if (isSelected) {
                MobileIcons.IconView chk =
                        MobileIcons.create(a, MobileIcons.IC_CHECK, 14.5f, p.accent);
                chk.setStrokeWidthUnits(2.3f);
                LinearLayout.LayoutParams clp =
                        new LinearLayout.LayoutParams(a.dp(14.5f), a.dp(14.5f));
                clp.leftMargin = a.dp(8);
                row.addView(chk, clp);
            }

            MobileMotion.bindPress(row, 0.97f);
            row.setOnClickListener(
                    v -> {
                        dlg.dismiss();
                        if (vid != null
                                && (currentVideo == null
                                        || !Objects.equals(vid.id, currentVideo.id))) {
                            show(a, site, vid, null);
                        }
                    });
            listCol.addView(row, new LinearLayout.LayoutParams(-1, -2));
        }
        listScroll.addView(listCol, new android.widget.ScrollView.LayoutParams(-1, -2));
        int estListH = Math.min(a.dp(248), seasonNums.size() * a.dp(46));
        card.addView(
                listScroll,
                new LinearLayout.LayoutParams(-1, seasonNums.size() > 5 ? estListH : -2));

        int screenW =
                a.windowWidth() > 0
                        ? a.windowWidth()
                        : a.getResources().getDisplayMetrics().widthPixels;
        int screenH =
                a.windowHeight() > 0
                        ? a.windowHeight()
                        : a.getResources().getDisplayMetrics().heightPixels;
        int bubbleW = Math.min(a.dp(212), Math.max(a.dp(168), screenW - a.dp(32)));

        FrameLayout host = new FrameLayout(a);
        host.setTag(MobileBottomSheet.DRAWER_TAG);
        host.setOnClickListener(v -> dlg.dismiss());
        int[] loc = new int[2];
        if (anchorView != null) {
            anchorView.getLocationOnScreen(loc);
        }
        int anchorW = anchorView != null ? anchorView.getWidth() : a.dp(56);
        int anchorH = anchorView != null ? anchorView.getHeight() : a.dp(24);
        int estTotalH = estListH + a.dp(38);
        boolean flipAbove =
                anchorView != null
                        && (loc[1] + anchorH + a.dp(6) + estTotalH > screenH - a.dp(24))
                        && (loc[1] - estTotalH - a.dp(6) > a.dp(36));
        int leftX = Math.max(a.dp(12), Math.min(screenW - bubbleW - a.dp(12), loc[0] - a.dp(8)));
        int topY =
                flipAbove
                        ? Math.max(a.dp(24), loc[1] - estTotalH - a.dp(6))
                        : Math.max(a.dp(36), loc[1] + anchorH + a.dp(6));

        FrameLayout.LayoutParams cardLp =
                new FrameLayout.LayoutParams(bubbleW, -2, Gravity.TOP | Gravity.LEFT);
        cardLp.leftMargin = leftX;
        cardLp.topMargin = topY;
        host.addView(card, cardLp);

        dlg.setContentView(host, new ViewGroup.LayoutParams(-1, -1));
        android.view.Window win = dlg.getWindow();
        if (win != null) {
            if (win.getDecorView() != null) {
                win.getDecorView().setTag(MobileBottomSheet.DRAWER_TAG);
            }
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x22000000));
            win.setLayout(-1, -1);
            win.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        if (!MobileMotion.isReduced(a)) {
            float pivotX =
                    Math.max(
                            a.dp(18),
                            Math.min(bubbleW - a.dp(18), (loc[0] + anchorW * 0.5f) - leftX));
            card.setPivotX(pivotX);
            card.setPivotY(flipAbove ? estTotalH : 0f);
            card.setAlpha(0f);
            card.setScaleX(0.86f);
            card.setScaleY(0.86f);
            card.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(165L)
                    .setInterpolator(MotionTokens.createDecelerateInterpolator())
                    .start();
        }
        dlg.show();
    }

    private static void showAllEpisodesDialog(
            MainActivity a,
            Cms.Site site,
            Cms.Video video,
            int lineIndex,
            Cms.Line line,
            boolean descending,
            int fallbackActiveEpIdx,
            LinearLayout panel,
            WatchHistory.Entry remembered,
            Map<Integer, Cms.Video> discoveredSeasons,
            Map<Integer, String> discoveredLabels) {
        MobileTheme.Palette p = MobileTheme.of(a);
        int total = line.episodes.size();
        LinearLayout grid = a.vertical();
        disableClippingCompat(grid);
        grid.setPadding(a.dp(2), a.dp(6), a.dp(2), a.dp(10));

        final Dialog[] dlgRef = {null};

        final boolean gridAiUnlocked = !a.isTvDevice() && AiBetaGate.isUnlocked(a);
        final boolean gridScrapeDisabled = MobileSeriesScrape.isScrapeDisabled(a, site, video);
        final int gridStoredCleanMode =
                !a.isTvDevice()
                        ? (gridScrapeDisabled
                                ? 1
                                : a.mobilePrefs().getInt(Prefs.EPISODE_CLEAN_MODE, 0))
                        : 0;
        float detailScreenDp =
                a.windowWidth() / Math.max(1f, a.getResources().getDisplayMetrics().density);
        int epCardWidthDp = detailScreenDp >= 720f ? 268 : (detailScreenDp >= 430f ? 248 : 232);
        int epCardWidthPx = a.dp(epCardWidthDp);
        int epCardHeightPx = Math.round(epCardWidthPx * 9f / 16f);

        final org.json.JSONObject boundWork = MobileSeriesScrape.load(a, site, video);
        final int epOffset = boundWork == null ? 0 : boundWork.optInt("offset", 0);
        boolean hasRichEpisodeMeta = false;
        if (total > 1 && (!activeTmdbEpisodes.isEmpty() || boundWork != null)) {
            for (int i = 0; i < Math.min(20, total); i++) {
                Cms.Episode sampleEp = line.episodes.get(i);
                int epNum = resolveEpisodeNumberForStill(sampleEp, i, epOffset, video.title);
                String t =
                        resolveEpisodeDisplayTitle(
                                epNum,
                                "",
                                true,
                                activeTmdbEpisodes,
                                boundWork,
                                video.title,
                                sampleEp != null ? sampleEp.name : "");
                String ov =
                        resolveEpisodeDisplayOverview(
                                epNum,
                                activeTmdbEpisodes,
                                boundWork,
                                video.title,
                                sampleEp != null ? sampleEp.name : "");
                if (!t.isEmpty() || !ov.isEmpty()) {
                    hasRichEpisodeMeta = true;
                    break;
                }
            }
        }
        boolean hasLongTitles = false;
        if (!hasRichEpisodeMeta) {
            for (int i = 0; i < Math.min(12, total); i++) {
                EpisodeDisplay sample =
                        parseEpisodeDisplay(
                                line.episodes.get(i).name,
                                i + 1,
                                gridAiUnlocked,
                                gridStoredCleanMode);
                if (sample.cleanTitle != null && sample.cleanTitle.length() > 11) {
                    hasLongTitles = true;
                    break;
                }
            }
        }
        float density = Math.max(1f, a.getResources().getDisplayMetrics().density);
        float sheetAvailDp = Math.min(520f, Math.max(280f, a.windowWidth() / density - 36f));
        int cols =
                MobileLargeScreenPolicy.detailEpisodeColumns(
                        sheetAvailDp, hasRichEpisodeMeta, hasLongTitles);
        final int precomputedGridMatchedIdx =
                (selectedEpisodeIndex >= 0
                                && selectedEpisodeIndex < total
                                && matchesSelectedEpisodeLine(lineIndex, line))
                        ? selectedEpisodeIndex
                        : (fallbackActiveEpIdx >= 0 && fallbackActiveEpIdx < total
                                ? fallbackActiveEpIdx
                                : -1);
        LinearLayout currentRow = null;
        for (int i = 0; i < total; i++) {
            final int visualIdx = i;
            final int posIdx = descending ? (total - 1 - i) : i;
            final Cms.Episode ep = line.episodes.get(posIdx);
            boolean isCurrent = (posIdx == precomputedGridMatchedIdx);
            EpisodeDisplay disp =
                    parseEpisodeDisplay(ep.name, posIdx + 1, gridAiUnlocked, gridStoredCleanMode);
            if (hasRichEpisodeMeta) {
                int epNum = resolveEpisodeNumberForStill(ep, posIdx, epOffset, video.title);
                TmdbService.EpisodeStill tmdbEp = epNum > 0 ? activeTmdbEpisodes.get(epNum) : null;
                String epTitle =
                        resolveEpisodeDisplayTitle(
                                epNum,
                                disp.cleanTitle,
                                total > 1,
                                activeTmdbEpisodes,
                                boundWork,
                                video.title,
                                ep.name);
                String epOverview =
                        resolveEpisodeDisplayOverview(
                                epNum, activeTmdbEpisodes, boundWork, video.title, ep.name);

                LinearLayout rowCard = a.vertical();
                rowCard.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
                rowCard.setBackground(
                        isCurrent
                                ? MobileTheme.outlinedBg(a, p.accentSoft, p.accent, 12)
                                : MobileTheme.subtleBg(a, 12));
                MobileMotion.bindPress(rowCard, 0.97f);

                LinearLayout topLine = a.row();
                topLine.setGravity(Gravity.CENTER_VERTICAL);
                TextView badge =
                        a.text(
                                "E"
                                        + String.format(
                                                Locale.US,
                                                "%02d",
                                                epNum > 0 ? epNum : (posIdx + 1)),
                                11f,
                                isCurrent ? p.accentOnFill : p.textSecondary);
                badge.setTypeface(null, Typeface.BOLD);
                badge.setPadding(a.dp(7), a.dp(2.5f), a.dp(7), a.dp(2.5f));
                badge.setBackground(
                        isCurrent ? MobileTheme.accentPillBg(a, 6) : MobileTheme.cardBg(a, 6));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(-2, -2);
                bLp.rightMargin = a.dp(8);
                topLine.addView(badge, bLp);

                TextView titleTv = a.text(epTitle, 13.5f, isCurrent ? p.accent : p.textPrimary);
                titleTv.setTypeface(null, Typeface.BOLD);
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                topLine.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1f));

                if (tmdbEp != null && tmdbEp.runtimeMinutes > 0) {
                    TextView rt = a.text(tmdbEp.runtimeMinutes + "分钟", 11f, p.textSecondary);
                    rt.setPadding(a.dp(6), 0, 0, 0);
                    topLine.addView(rt);
                }
                rowCard.addView(topLine, new LinearLayout.LayoutParams(-1, -2));

                if (!epOverview.isEmpty()) {
                    TextView ovTv = a.text(epOverview, 12f, p.textSecondary);
                    ovTv.setMaxLines(2);
                    ovTv.setEllipsize(TextUtils.TruncateAt.END);
                    ovTv.setLineSpacing(a.dp(2f), 1.0f);
                    ovTv.setPadding(0, a.dp(5), 0, 0);
                    rowCard.addView(ovTv, new LinearLayout.LayoutParams(-1, -2));
                }

                rowCard.setOnClickListener(
                        v -> {
                            if (dlgRef[0] != null) dlgRef[0].dismiss();
                            awaitingExplicitReselection = false;
                            userSelectedDetailTarget = true;
                            selectedEpisodeLine = line.name == null ? "" : line.name;
                            selectedEpisodeLineId = line.lineId();
                            selectedEpisodeLineIndex = lineIndex;
                            selectedEpisodeIndex = posIdx;
                            int targetPage = visualIdx / 50;
                            renderMobileEpisodes(
                                    a,
                                    site,
                                    video,
                                    lineIndex,
                                    targetPage,
                                    panel,
                                    remembered,
                                    discoveredSeasons,
                                    discoveredLabels);
                        });
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-1, -2);
                rLp.setMargins(a.dp(2), a.dp(4), a.dp(2), a.dp(4));
                grid.addView(rowCard, rLp);
                continue;
            }
            if (i % cols == 0) {
                currentRow = a.row();
                disableClippingCompat(currentRow);
                grid.addView(currentRow, new LinearLayout.LayoutParams(-1, -2));
            }
            TextView cell = a.text(disp.cleanTitle, 13, isCurrent ? p.accentOnFill : p.textPrimary);
            cell.setTypeface(null, isCurrent ? Typeface.BOLD : Typeface.NORMAL);
            cell.setGravity(cols == 1 ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
            cell.setSingleLine(true);
            cell.setEllipsize(TextUtils.TruncateAt.END);
            cell.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
            cell.setBackground(
                    isCurrent ? MobileTheme.accentPillBg(a, 11) : MobileTheme.pillBg(a, false, 11));
            MobileMotion.bindPress(cell, 0.94f);
            cell.setOnClickListener(
                    v -> {
                        if (dlgRef[0] != null) dlgRef[0].dismiss();
                        awaitingExplicitReselection = false;
                        userSelectedDetailTarget = true;
                        selectedEpisodeLine = line.name == null ? "" : line.name;
                        selectedEpisodeLineId = line.lineId();
                        selectedEpisodeLineIndex = lineIndex;
                        selectedEpisodeIndex = posIdx;
                        int targetPage = visualIdx / 50;
                        renderMobileEpisodes(
                                a,
                                site,
                                video,
                                lineIndex,
                                targetPage,
                                panel,
                                remembered,
                                discoveredSeasons,
                                discoveredLabels);
                    });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, a.dp(42), 1f);
            lp.setMargins(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
            currentRow.addView(cell, lp);
        }
        if (!hasRichEpisodeMeta && currentRow != null && total % cols != 0) {
            for (int pad = total % cols; pad < cols; pad++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 1, 1f);
                lp.setMargins(a.dp(4), a.dp(4), a.dp(4), a.dp(4));
                currentRow.addView(new View(a), lp);
            }
        }
        dlgRef[0] =
                MobileBottomSheet.show(
                        a,
                        "全部剧集 · " + line.name,
                        "共 " + total + " 集 · 点击定位至对应剧集卡片",
                        null,
                        null,
                        grid,
                        true);
    }

    static final class SeasonMeta {
        final String baseTitle;
        final int seasonNumber;
        final String seasonLabel;
        final boolean explicit;

        SeasonMeta(String baseTitle, int seasonNumber, String seasonLabel, boolean explicit) {
            this.baseTitle = baseTitle;
            this.seasonNumber = seasonNumber;
            this.seasonLabel = seasonLabel;
            this.explicit = explicit;
        }
    }

    static int parseChineseNumber(String raw) {
        return SeasonParser.parseChineseNumber(raw);
    }

    static SeasonMeta parseSeasonMeta(String rawTitle) {
        SeasonParser.SeasonMeta sm = SeasonParser.parseSeasonMeta(rawTitle);
        return new SeasonMeta(sm.baseTitle, sm.seasonNumber, sm.seasonLabel, sm.explicit);
    }

    static void updateRatingBadges(
            TextView doubanBadge, TextView rtBadge, Cms.Video v, double resolvedDouban) {
        updateRatingBadges(doubanBadge, rtBadge, v, resolvedDouban, -1);
    }

    static void updateRatingBadges(
            TextView doubanBadge,
            TextView rtBadge,
            Cms.Video v,
            double resolvedDouban,
            int resolvedRtPercent) {
        ImmersivePoster.Ratings local = ImmersivePoster.extractImmediateRatings(v);
        double dbScore = resolvedDouban >= 2.0 ? resolvedDouban : local.douban;
        int rtPct = resolvedRtPercent > 0 ? resolvedRtPercent : local.rtPercent;
        if (dbScore >= 2.0 && dbScore <= 9.9) {
            doubanBadge.setText(String.format(Locale.US, "豆瓣 %.1f", dbScore));
            doubanBadge.setVisibility(View.VISIBLE);
        } else {
            doubanBadge.setText("");
            doubanBadge.setVisibility(View.GONE);
        }
        if (rtPct >= 1 && rtPct <= 100) {
            rtBadge.setText("烂番茄 " + rtPct + "%");
            rtBadge.setVisibility(View.VISIBLE);
        } else {
            rtBadge.setText("");
            rtBadge.setVisibility(View.GONE);
        }
    }

    private static String normalizeBaseKey(String s) {
        return SeasonParser.normalizeBaseKey(s);
    }

    private static void populateSmallSeasonDrawerButton(
            final MainActivity a,
            final MobileTheme.Palette p,
            final LinearLayout seasonBtn,
            final Cms.Site site,
            final Cms.Video currentVideo,
            final SeasonMeta curMeta,
            final Map<Integer, Cms.Video> bySeason,
            final Map<Integer, String> labels) {
        seasonBtn.removeAllViews();
        String compactBadge = formatCompactSeasonBadgeLabel(curMeta, labels);
        seasonBtn.setContentDescription(compactBadge + "（共" + bySeason.size() + "季，点击选择季数）");
        TextView seasonTitle = a.text(compactBadge, 10.8f, DETAIL_INK_ACCENT);
        seasonTitle.setTypeface(null, Typeface.BOLD);
        seasonTitle.setSingleLine(true);
        seasonTitle.setEllipsize(TextUtils.TruncateAt.END);
        seasonTitle.setMaxWidth(a.dp(68));
        seasonBtn.addView(seasonTitle);

        MobileIcons.IconView seasonChev =
                MobileIcons.create(a, MobileIcons.IC_CHEVRON_DOWN, 9.5f, DETAIL_INK_ACCENT);
        seasonChev.setStrokeWidthUnits(2.2f);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(a.dp(9.5f), a.dp(9.5f));
        scLp.leftMargin = a.dp(2);
        seasonBtn.addView(seasonChev, scLp);

        seasonBtn.setOnClickListener(
                v ->
                        showSeasonPopoverBubble(
                                a, seasonBtn, site, currentVideo, curMeta, bySeason, labels));
    }

    private static void renderStadiumCastNameplates(
            final MainActivity a,
            final MobileTheme.Palette p,
            final HorizontalScrollView castScroll,
            final LinearLayout castRow,
            final List<MobileCastAvatarService.CastMember> members,
            final Cms.Site curSite,
            final Cms.Video curVideo) {
        castRow.removeAllViews();
        if (members == null || members.isEmpty()) {
            castScroll.setVisibility(View.GONE);
            return;
        }
        castScroll.setVisibility(View.VISIBLE);
        int[][] gradients = {
            {0xFF364FC7, 0xFF1E2E7A},
            {0xFFBE3455, 0xFF7A1D36},
            {0xFF0F766E, 0xFF0A4A46},
            {0xFFB45309, 0xFF78350F},
            {0xFF6D28D9, 0xFF4C1D95},
            {0xFF0369A1, 0xFF0C4A6E}
        };
        final int outerW = a.dp(50);
        final int outerH = a.dp(72);
        final int bezelPad = a.dp(2.6f);
        final int innerW = outerW - bezelPad * 2;
        final int innerH = outerH - bezelPad * 2;

        for (int ci = 0; ci < members.size(); ci++) {
            final MobileCastAvatarService.CastMember member = members.get(ci);
            if (member == null || member.name.isEmpty()) continue;

            LinearLayout item = a.vertical();
            item.setTag("detail-cast-nameplate-" + ci);
            item.setGravity(Gravity.CENTER_HORIZONTAL);

            // Outer Luxury Stadium Nameplate Bezel (metallic specular glass rim + dark matting
            // groove)
            final FrameLayout stadiumBezel = new FrameLayout(a);
            stadiumBezel.setTag("detail-cast-bezel-" + ci);
            stadiumBezel.setBackground(new ActorNameplateRimDrawable(a));
            stadiumBezel.setPadding(bezelPad, bezelPad, bezelPad, bezelPad);
            if (Build.VERSION.SDK_INT >= 21) {
                stadiumBezel.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                UiCompat.setElevation(stadiumBezel, a.dp(4.5f));
            }

            // Concentric Inner Stadium HD Portrait Window centered inside the bezel
            FrameLayout portraitCore = new FrameLayout(a);
            int[] pair = gradients[Math.abs(member.name.hashCode()) % gradients.length];
            GradientDrawable coreBg =
                    new GradientDrawable(GradientDrawable.Orientation.TL_BR, pair);
            coreBg.setCornerRadius(a.dp(999f));
            portraitCore.setBackground(coreBg);
            if (Build.VERSION.SDK_INT >= 21) {
                portraitCore.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
                UiCompat.setClipToOutline(portraitCore, true);
            }

            String init = member.name.substring(0, 1).toUpperCase(Locale.ROOT);
            final TextView initTv = a.text(init, 15f, Color.WHITE);
            initTv.setTypeface(null, Typeface.BOLD);
            portraitCore.addView(initTv, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

            final ImageView portraitImg = new ImageView(a);
            portraitImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            portraitCore.addView(portraitImg, new FrameLayout.LayoutParams(-1, -1));

            // Optical depth sheen + soft bottom framing vignette so bright studio portraits sit
            // recessed
            View portraitDepthGlaze = new View(a);
            portraitDepthGlaze.setBackground(
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0x2AFFFFFF, 0x00000000, 0x00000000, 0x4206080E}));
            portraitCore.addView(portraitDepthGlaze, new FrameLayout.LayoutParams(-1, -1));

            View innerMatteRim = new View(a);
            GradientDrawable rimGd = new GradientDrawable();
            rimGd.setColor(Color.TRANSPARENT);
            rimGd.setCornerRadius(a.dp(999f));
            rimGd.setStroke(Math.max(1, a.dp(0.9f)), 0x6B080B12);
            innerMatteRim.setBackground(rimGd);
            portraitCore.addView(innerMatteRim, new FrameLayout.LayoutParams(-1, -1));

            stadiumBezel.addView(
                    portraitCore, new FrameLayout.LayoutParams(innerW, innerH, Gravity.CENTER));
            item.addView(stadiumBezel, new LinearLayout.LayoutParams(outerW, outerH));

            if (!a.privateMode && !member.avatarUrl.isEmpty()) {
                MobileCastAvatarService.loadPortraitBitmap(
                        a,
                        member.avatarUrl,
                        portraitImg,
                        innerW * 2,
                        innerH * 2,
                        true,
                        bmp -> initTv.setVisibility(View.GONE));
            }

            TextView nameTv = a.text(member.name, 10.8f, DETAIL_INK_PRIMARY);
            nameTv.setTypeface(null, Typeface.BOLD);
            nameTv.setGravity(Gravity.CENTER);
            nameTv.setSingleLine(true);
            nameTv.setEllipsize(TextUtils.TruncateAt.END);
            nameTv.setPadding(0, a.dp(5f), 0, 0);
            item.addView(nameTv, new LinearLayout.LayoutParams(a.dp(62), -2));

            String roleLabel = member.role.isEmpty() ? "主演" : member.role;
            TextView roleTv = a.text(roleLabel, 9.4f, DETAIL_INK_TERTIARY);
            roleTv.setGravity(Gravity.CENTER);
            roleTv.setSingleLine(true);
            roleTv.setEllipsize(TextUtils.TruncateAt.END);
            roleTv.setPadding(0, a.dp(1f), 0, 0);
            item.addView(roleTv, new LinearLayout.LayoutParams(a.dp(62), -2));

            MobileMotion.bindTactilePress(item, 0.95f);
            item.setOnClickListener(
                    v -> {
                        int[] loc = new int[2];
                        stadiumBezel.getLocationInWindow(loc);
                        android.graphics.Rect bounds =
                                (stadiumBezel.getWidth() > 0 && stadiumBezel.getHeight() > 0)
                                        ? new android.graphics.Rect(
                                                loc[0],
                                                loc[1],
                                                loc[0] + stadiumBezel.getWidth(),
                                                loc[1] + stadiumBezel.getHeight())
                                        : null;
                        Bitmap previewBmp = null;
                        if (portraitImg.getDrawable()
                                instanceof android.graphics.drawable.BitmapDrawable) {
                            Bitmap b =
                                    ((android.graphics.drawable.BitmapDrawable)
                                                    portraitImg.getDrawable())
                                            .getBitmap();
                            if (b != null && !b.isRecycled()) previewBmp = b;
                        }
                        MobileActorProfileScreen.AvatarOrigin origin =
                                bounds == null
                                        ? null
                                        : new MobileActorProfileScreen.AvatarOrigin(
                                                bounds,
                                                previewBmp,
                                                stadiumBezel.getWidth() * 0.5f,
                                                stadiumBezel);
                        MobileActorProfileScreen.open(a, member, curSite, curVideo, origin);
                    });

            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-2, -2);
            if (ci + 1 < members.size()) ilp.rightMargin = a.dp(9);
            castRow.addView(item, ilp);
        }
    }

    /**
     * Collector-grade metallic specular glass rim for stadium actor portrait nameplates: combines a
     * frosted titanium outer fill, diagonal specular highlight rim stroke, and recessed inner
     * shadow bevel with zero offscreen bitmap allocations.
     */
    private static final class ActorNameplateRimDrawable
            extends android.graphics.drawable.Drawable {
        private final float strokeOuterPx;
        private final float strokeInnerPx;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outerRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerBevelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF rect = new android.graphics.RectF();
        private final android.graphics.RectF outerStrokeRect = new android.graphics.RectF();
        private final android.graphics.RectF innerStrokeRect = new android.graphics.RectF();

        ActorNameplateRimDrawable(MainActivity a) {
            this.strokeOuterPx = Math.max(1.5f, a.dp(1.35f));
            this.strokeInnerPx = Math.max(1f, a.dp(0.85f));
            outerRimPaint.setStyle(Paint.Style.STROKE);
            outerRimPaint.setStrokeWidth(strokeOuterPx);
            innerBevelPaint.setStyle(Paint.Style.STROKE);
            innerBevelPaint.setStrokeWidth(strokeInnerPx);
        }

        @Override
        protected void onBoundsChange(android.graphics.Rect b) {
            super.onBoundsChange(b);
            if (b.width() <= 0 || b.height() <= 0) return;
            rect.set(b.left, b.top, b.right, b.bottom);
            float hOut = strokeOuterPx * 0.5f;
            outerStrokeRect.set(b.left + hOut, b.top + hOut, b.right - hOut, b.bottom - hOut);
            float hIn = strokeOuterPx + strokeInnerPx * 0.5f;
            innerStrokeRect.set(b.left + hIn, b.top + hIn, b.right - hIn, b.bottom - hIn);

            fillPaint.setShader(
                    new LinearGradient(
                            b.left,
                            b.top,
                            b.right,
                            b.bottom,
                            new int[] {0x42FFFFFF, 0x1CC8DCFF, 0x260F172A, 0x36DCE8FF},
                            new float[] {0f, 0.35f, 0.72f, 1f},
                            Shader.TileMode.CLAMP));
            outerRimPaint.setShader(
                    new LinearGradient(
                            b.left,
                            b.top,
                            b.right,
                            b.bottom,
                            new int[] {0xE6FFFFFF, 0x68CBE0FF, 0x26FFFFFF, 0x8AA6C4EC},
                            new float[] {0f, 0.34f, 0.68f, 1f},
                            Shader.TileMode.CLAMP));
            innerBevelPaint.setColor(0x52080A10);
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.isEmpty()) return;
            float r = Math.min(rect.width(), rect.height()) * 0.5f;
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(outerStrokeRect, r, r, outerRimPaint);
            canvas.drawRoundRect(
                    innerStrokeRect,
                    Math.max(0f, r - strokeOuterPx),
                    Math.max(0f, r - strokeOuterPx),
                    innerBevelPaint);
        }

        @Override
        public void getOutline(android.graphics.Outline outline) {
            if (Build.VERSION.SDK_INT >= 21) {
                android.graphics.Rect b = getBounds();
                if (!b.isEmpty()) {
                    outline.setRoundRect(b, Math.min(b.width(), b.height()) * 0.5f);
                }
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            outerRimPaint.setAlpha(alpha);
            innerBevelPaint.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter cf) {
            fillPaint.setColorFilter(cf);
            outerRimPaint.setColorFilter(cf);
            innerBevelPaint.setColorFilter(cf);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private static View buildHarmonyCompactEpisodeTile(
            final MainActivity a,
            final MobileTheme.Palette p,
            final Cms.Site site,
            final Cms.Video video,
            final Cms.Line line,
            final Cms.Episode ep,
            final int posIdx,
            final int safeLineIdx,
            final int safePage,
            final boolean isCurrent,
            final boolean renderAiUnlocked,
            final int renderStoredCleanMode,
            final EpisodeSelectionState selectionState) {
        int intrinsicEpNum = extractIntrinsicEpisodeNumber(ep, video != null ? video.title : "");
        int shownTileEpNum = intrinsicEpNum > 0 ? intrinsicEpNum : (posIdx + 1);
        EpisodeDisplay disp =
                parseEpisodeDisplay(
                        ep.name, shownTileEpNum, renderAiUnlocked, renderStoredCleanMode);
        String tileText =
                (disp.cleanTitle != null && disp.cleanTitle.length() <= 7)
                        ? disp.cleanTitle
                        : ("第" + shownTileEpNum + "集");
        TextView tile = a.text(tileText, 12.5f, isCurrent ? p.accentOnFill : DETAIL_INK_PRIMARY);
        tile.setTag("ep-card:" + line.name + ":" + posIdx);
        tile.setTypeface(null, Typeface.BOLD);
        tile.setGravity(Gravity.CENTER);
        tile.setSingleLine(true);
        tile.setEllipsize(TextUtils.TruncateAt.END);
        tile.setMinimumHeight(a.dp(42));
        tile.setPadding(a.dp(6), a.dp(10), a.dp(6), a.dp(10));
        tile.setBackground(
                isCurrent ? MobileTheme.accentPillBg(a, 12f) : detailPosterChipBg(a, false, 12f));
        MobileMotion.bindTactilePress(tile, 0.96f);
        tile.setOnClickListener(
                v -> {
                    awaitingExplicitReselection = false;
                    userSelectedDetailTarget = true;
                    selectedEpisodeLine = line.name == null ? "" : line.name;
                    selectedEpisodeLineId = line.lineId();
                    selectedEpisodeLineIndex = safeLineIdx;
                    selectedEpisodeIndex = posIdx;
                    activeDetailLineIndex = safeLineIdx;
                    activeDetailPage = safePage;
                    selectionState.applySelection(a, posIdx);
                    handleDetailEpisodeTap(a, site, video, line, ep, posIdx + 1, false);
                });
        tile.setOnLongClickListener(
                v -> {
                    MobileDownloads.enqueue(a, site, video, line, Collections.singletonList(ep));
                    return true;
                });
        selectionState.putNumPill(posIdx, tile);
        return tile;
    }

    private static View buildHarmonyDetailListEpisodeCard(
            final MainActivity a,
            final MobileTheme.Palette p,
            final Cms.Site site,
            final Cms.Video video,
            final Cms.Line line,
            final Cms.Episode ep,
            final int posIdx,
            final int safeLineIdx,
            final int safePage,
            final boolean isCurrent,
            final boolean verticalCell,
            final int epOffset,
            final org.json.JSONObject boundWork,
            final Bitmap currentBackdropBmp,
            final boolean renderAiUnlocked,
            final int renderStoredCleanMode,
            final EpisodeSelectionState selectionState) {
        int stillEpNum = resolveEpisodeNumberForStill(ep, posIdx, epOffset, video.title);
        int shownEpNum = stillEpNum > 0 ? stillEpNum : (posIdx + 1);
        EpisodeDisplay disp =
                parseEpisodeDisplay(ep.name, shownEpNum, renderAiUnlocked, renderStoredCleanMode);

        LinearLayout itemBox = verticalCell ? a.vertical() : a.row();
        itemBox.setTag("ep-card:" + line.name + ":" + posIdx);
        if (!verticalCell) itemBox.setGravity(Gravity.CENTER_VERTICAL);
        itemBox.setPadding(a.dp(9), a.dp(8), a.dp(10), a.dp(8));
        GradientDrawable cardBg = detailPosterCardBg(a, 16f);
        if (isCurrent) {
            cardBg.setStroke(a.dp(1.5f), p.accent);
        }
        itemBox.setBackground(cardBg);
        MobileMotion.bindTactilePress(itemBox, 0.97f);
        itemBox.setOnClickListener(
                v -> {
                    awaitingExplicitReselection = false;
                    userSelectedDetailTarget = true;
                    selectedEpisodeLine = line.name == null ? "" : line.name;
                    selectedEpisodeLineId = line.lineId();
                    selectedEpisodeLineIndex = safeLineIdx;
                    selectedEpisodeIndex = posIdx;
                    activeDetailLineIndex = safeLineIdx;
                    activeDetailPage = safePage;
                    selectionState.applySelection(a, posIdx);
                    handleDetailEpisodeTap(a, site, video, line, ep, posIdx + 1, false);
                });
        itemBox.setOnLongClickListener(
                v -> {
                    MobileDownloads.enqueue(a, site, video, line, Collections.singletonList(ep));
                    return true;
                });

        FrameLayout thumbBox = new FrameLayout(a);
        thumbBox.setBackground(MobileTheme.subtleBg(a, 10));
        thumbBox.setClipToOutline(true);
        EpisodeStillCropView still = new EpisodeStillCropView(a, posIdx, stillEpNum);
        thumbBox.addView(still, new FrameLayout.LayoutParams(-1, -1));
        String epStillUrl = resolveEpisodeStillUrl(stillEpNum, activeTmdbEpisodes, boundWork);
        if (!epStillUrl.isEmpty()) {
            still.setCustomStillBound(true);
            a.poster(epStillUrl, still, false);
        } else if (currentBackdropBmp != null && !currentBackdropBmp.isRecycled()) {
            still.setImageBitmap(currentBackdropBmp);
        } else if (video.poster != null && !video.poster.isEmpty()) {
            a.poster(video.poster, still, false);
        }

        LinearLayout ePill = a.row();
        ePill.setGravity(Gravity.CENTER_VERTICAL);
        ePill.setPadding(a.dp(6), a.dp(2), a.dp(6), a.dp(2));
        ePill.setBackground(isCurrent ? MobileTheme.accentPillBg(a, 5) : a.bg(0xB80A0B0E, 5));
        TextView badge =
                a.text(
                        stillEpNum > 0
                                ? ("E" + String.format(Locale.US, "%02d", stillEpNum))
                                : (disp.cleanTitle != null
                                                && !disp.cleanTitle.isEmpty()
                                                && disp.cleanTitle.length() <= 4
                                        ? disp.cleanTitle
                                        : ("E" + String.format(Locale.US, "%02d", posIdx + 1))),
                        9.8f,
                        isCurrent ? p.accentOnFill : Color.WHITE);
        badge.setTypeface(null, Typeface.BOLD);
        ePill.addView(badge);
        FrameLayout.LayoutParams blp =
                new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.LEFT);
        blp.setMargins(a.dp(5), a.dp(5), a.dp(5), a.dp(5));
        thumbBox.addView(ePill, blp);

        if (verticalCell) {
            LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(-1, a.dp(82));
            tbLp.bottomMargin = a.dp(7);
            itemBox.addView(thumbBox, tbLp);
        } else {
            LinearLayout.LayoutParams tbLp = new LinearLayout.LayoutParams(a.dp(116), a.dp(66));
            tbLp.rightMargin = a.dp(10);
            itemBox.addView(thumbBox, tbLp);
        }

        LinearLayout info = a.vertical();
        String fallbackHeadline =
                disp.cleanTitle.startsWith("第")
                        ? disp.cleanTitle
                        : ("第 " + shownEpNum + " 集 · " + disp.cleanTitle);
        String headline =
                resolveEpisodeDisplayTitle(
                        stillEpNum,
                        fallbackHeadline,
                        true,
                        activeTmdbEpisodes,
                        boundWork,
                        video.title,
                        ep.name);
        TextView tTv = a.text(headline, 13f, isCurrent ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
        tTv.setTypeface(null, Typeface.BOLD);
        tTv.setSingleLine(true);
        tTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(tTv);

        String ov =
                resolveEpisodeDisplayOverview(
                        stillEpNum, activeTmdbEpisodes, boundWork, video.title, ep.name);
        TextView ovTv =
                a.text(
                        ov.isEmpty()
                                ? (line.name
                                        + (disp.specBadge != null ? (" · " + disp.specBadge) : ""))
                                : ov,
                        11.2f,
                        DETAIL_INK_SECONDARY);
        ovTv.setMaxLines(2);
        ovTv.setEllipsize(TextUtils.TruncateAt.END);
        ovTv.setPadding(0, a.dp(3), 0, 0);
        info.addView(ovTv);

        if (verticalCell) {
            itemBox.addView(info, new LinearLayout.LayoutParams(-1, -2));
        } else {
            itemBox.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        return itemBox;
    }

    private static boolean updateSeasonControlsInPlace(
            final MainActivity a,
            final Cms.Site site,
            final Cms.Video currentVideo,
            final LinearLayout episodePanel,
            final SeasonMeta curMeta,
            final Map<Integer, Cms.Video> bySeason,
            final Map<Integer, String> labels) {
        if (episodePanel == null || bySeason.size() < 2) return false;
        View pickerView = episodePanel.findViewWithTag("detail-season-picker");
        if (!(pickerView instanceof LinearLayout)) {
            return false;
        }
        LinearLayout seasonBtn = (LinearLayout) pickerView;
        MobileTheme.Palette p = MobileTheme.of(a);
        populateSmallSeasonDrawerButton(
                a, p, seasonBtn, site, currentVideo, curMeta, bySeason, labels);
        seasonBtn.setVisibility(View.VISIBLE);
        return true;
    }

    static void populateRelatedSeasons(
            final MainActivity a,
            final Cms.Site site,
            final Cms.Video currentVideo,
            final LinearLayout episodePanel,
            final int currentLineIdx,
            final int currentPageIdx,
            final WatchHistory.Entry remembered,
            final Map<Integer, Cms.Video> bySeason,
            final Map<Integer, String> labels) {
        final SeasonMeta curMeta = parseSeasonMeta(currentVideo.title);
        if (!curMeta.explicit) return;
        final String baseKey = normalizeBaseKey(curMeta.baseTitle);
        if (baseKey.isEmpty()) return;
        final int ticket = a.generation;
        a.submitPage(
                () -> {
                    try {
                        List<Cms.Video> found =
                                Cms.listing(
                                                SourceController.engine(a, site)
                                                        .search(curMeta.baseTitle, 1))
                                        .videos;
                        if (found == null || found.isEmpty()) return;
                        final Map<Integer, Cms.Video> foundSeasons = new TreeMap<>();
                        final Map<Integer, String> foundLabels = new TreeMap<>();
                        for (Cms.Video cand : found) {
                            if (cand == null || cand.title == null) continue;
                            SeasonMeta candMeta = parseSeasonMeta(cand.title);
                            if (!baseKey.equals(normalizeBaseKey(candMeta.baseTitle))) continue;
                            if (!curMeta.explicit
                                    && !candMeta.explicit
                                    && !Objects.equals(cand.id, currentVideo.id)) {
                                continue;
                            }
                            if (!foundSeasons.containsKey(candMeta.seasonNumber)) {
                                foundSeasons.put(candMeta.seasonNumber, cand);
                                foundLabels.put(candMeta.seasonNumber, candMeta.seasonLabel);
                            }
                        }
                        if (foundSeasons.isEmpty()) return;
                        a.ui.post(
                                () -> {
                                    if (a.isFinishing()
                                            || a.isDestroyed()
                                            || ticket != a.generation
                                            || episodePanel == null
                                            || !episodePanel.isAttachedToWindow()) return;
                                    boolean added = false;
                                    for (Map.Entry<Integer, Cms.Video> entry :
                                            foundSeasons.entrySet()) {
                                        Integer sNum = entry.getKey();
                                        if (!bySeason.containsKey(sNum)) {
                                            bySeason.put(sNum, entry.getValue());
                                            labels.put(sNum, foundLabels.get(sNum));
                                            added = true;
                                        }
                                    }
                                    if (!added || bySeason.size() < 2) return;
                                    if (updateSeasonControlsInPlace(
                                            a,
                                            site,
                                            currentVideo,
                                            episodePanel,
                                            curMeta,
                                            bySeason,
                                            labels)) {
                                        return;
                                    }
                                    int liveLineIdx =
                                            resolveCurrentDetailLineIndex(
                                                    a, currentVideo, currentLineIdx);
                                    int livePageIdx =
                                            resolveCurrentDetailPageIndex(
                                                    a, currentVideo, liveLineIdx, currentPageIdx);
                                    renderMobileEpisodes(
                                            a,
                                            site,
                                            currentVideo,
                                            liveLineIdx,
                                            livePageIdx,
                                            episodePanel,
                                            remembered,
                                            bySeason,
                                            labels);
                                });
                    } catch (Exception ignored) {
                    }
                });
    }

    static final int MINI_TITLE_SCALE_MIN = 80;
    static final int MINI_TITLE_SCALE_DEFAULT = 100;
    static final int MINI_TITLE_SCALE_MAX = 160;

    static int clampMiniTitleScale(int raw) {
        if (raw <= 0) return MINI_TITLE_SCALE_DEFAULT;
        return Math.max(MINI_TITLE_SCALE_MIN, Math.min(MINI_TITLE_SCALE_MAX, raw));
    }

    static String describeMiniTitleScale(int raw) {
        int s = clampMiniTitleScale(raw);
        if (s <= 88) return "紧凑 · " + s + "%";
        if (s <= 112) return "标准 · " + s + "%";
        if (s <= 138) return "偏大 · " + s + "%";
        return "超大 · " + s + "%";
    }

    /**
     * Pure-JVM geometry calculator for the inline mini-player companion artistic title. Returns
     * {@code [maxWidthPx, maxHeightPx, fontScalePermille]} so 100% default renders crisply at 44dp
     * height (vs cramped legacy 30dp) and scales up to 70dp without colliding with the 3 orbs.
     */
    static int[] computeMiniCompanionTitleBoundsPx(
            int scalePercent, int windowWidthPx, float density) {
        float d = Math.max(1f, density);
        float factor = clampMiniTitleScale(scalePercent) / 100f;
        int maxH = Math.max(Math.round(32f * d), Math.round(44f * factor * d));
        int targetW = Math.round((224f + Math.max(0f, factor - 1f) * 90f) * d);
        int availW =
                windowWidthPx > 0
                        ? Math.max(Math.round(120f * d), windowWidthPx - Math.round(156f * d))
                        : targetW;
        int maxW = Math.min(targetW, availW);
        int fontScalePermille =
                Math.round(Math.max(0.74f, Math.min(1.24f, 0.90f * factor)) * 1000f);
        return new int[] {maxW, maxH, fontScalePermille};
    }

    static void refreshActiveMiniCompanionTitleSize(MainActivity a) {
        if (a == null || a.root == null) return;
        View v = a.root.findViewWithTag("mini-companion-artistic-title");
        if (!(v instanceof MobileArtisticTitleView)) return;
        MobileArtisticTitleView miniArtTitle = (MobileArtisticTitleView) v;
        int scale =
                clampMiniTitleScale(
                        a.mobilePrefs()
                                .getInt(
                                        Prefs.MINI_PLAYER_ARTISTIC_TITLE_SCALE,
                                        MINI_TITLE_SCALE_DEFAULT));
        float density = Math.max(1f, a.getResources().getDisplayMetrics().density);
        int[] bounds = computeMiniCompanionTitleBoundsPx(scale, a.windowWidth(), density);
        miniArtTitle.configureLayout(
                bounds[0],
                bounds[1],
                false,
                true,
                true,
                bounds[2] / 1000f,
                MobileMotion.isReduced(a));
        miniArtTitle.requestLayout();
    }

    static void showMiniTitleSizeSheet(final MainActivity a, final Runnable onChanged) {
        if (a == null) return;
        final MobileTheme.Palette p = MobileTheme.of(a);
        final int accent = p.accent;
        final int pillBg = p.isDark ? 0x1EFFFFFF : 0x14000000;
        final int[] curScale = {
            clampMiniTitleScale(
                    a.mobilePrefs()
                            .getInt(
                                    Prefs.MINI_PLAYER_ARTISTIC_TITLE_SCALE,
                                    MINI_TITLE_SCALE_DEFAULT))
        };

        LinearLayout root = a.vertical();
        root.setTag("mini-title-size-config");

        TextView desc = a.text("调节小窗播放页下半部分的剧集艺术字高度，调整后立即生效并自动记忆。", 12.5f, p.textSecondary);
        desc.setPadding(a.dp(2), 0, a.dp(2), a.dp(10));
        root.addView(desc);

        // Live preview card simulating the mini-player companion header
        FrameLayout previewBox = new FrameLayout(a);
        previewBox.setBackground(a.bg(0xFF0E131D, 14));
        previewBox.setPadding(a.dp(14), a.dp(12), a.dp(14), a.dp(12));
        LinearLayout previewRow = a.row();
        previewRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout previewLeft = a.vertical();
        final MobileArtisticTitleView previewArt = new MobileArtisticTitleView(a);
        String previewName = "MARCO 影院";
        View liveMini =
                a.root != null ? a.root.findViewWithTag("mini-companion-artistic-title") : null;
        if (liveMini instanceof MobileArtisticTitleView) {
            CharSequence cd = liveMini.getContentDescription();
            if (cd != null && !cd.toString().trim().isEmpty()) {
                previewName = cd.toString().trim();
            }
        }
        previewArt.showFallbackNow(previewName, "");
        previewLeft.addView(previewArt, new LinearLayout.LayoutParams(-2, -2));
        TextView previewSub = a.text("小窗播放中 · 第 1 集", 11f, 0xA8FFFFFF);
        previewSub.setPadding(0, a.dp(3), 0, 0);
        previewLeft.addView(previewSub);
        previewRow.addView(previewLeft, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView previewPill = a.text(describeMiniTitleScale(curScale[0]), 11f, Color.WHITE);
        previewPill.setTypeface(null, Typeface.BOLD);
        previewPill.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
        previewPill.setBackground(a.bg(0x30FFFFFF, 999));
        previewRow.addView(previewPill, new LinearLayout.LayoutParams(-2, -2));
        previewBox.addView(
                previewRow, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL));
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(-1, a.dp(104));
        pvLp.bottomMargin = a.dp(12);
        root.addView(previewBox, pvLp);

        // 4 Quick Presets (紧凑 80% / 标准 100% / 偏大 125% / 超大 150%)
        final int[] presets = {80, 100, 125, 150};
        final String[] presetLabels = {"紧凑", "标准", "偏大", "超大"};
        final TextView[] presetChips = new TextView[presets.length];
        LinearLayout presetRow = a.row();
        presetRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout scaleHdr = a.row();
        scaleHdr.setGravity(Gravity.CENTER_VERTICAL);
        scaleHdr.setPadding(a.dp(2), a.dp(12), a.dp(2), a.dp(4));
        TextView scaleLbl = a.text("精细大小比例", 13f, p.textPrimary);
        scaleLbl.setTypeface(null, Typeface.BOLD);
        scaleHdr.addView(scaleLbl, new LinearLayout.LayoutParams(0, -2, 1f));
        final TextView scaleValTv = a.text(curScale[0] + "%", 12.5f, accent);
        scaleValTv.setTypeface(null, Typeface.BOLD);
        scaleHdr.addView(scaleValTv);

        final SeekBar scaleBar = new SeekBar(a);
        scaleBar.setMax(MINI_TITLE_SCALE_MAX - MINI_TITLE_SCALE_MIN);
        scaleBar.setProgress(curScale[0] - MINI_TITLE_SCALE_MIN);
        UiCompat.tintSeekBar(scaleBar, accent, Color.WHITE);

        final Runnable refreshPreview =
                () -> {
                    int s = clampMiniTitleScale(curScale[0]);
                    scaleValTv.setText(s + "%");
                    previewPill.setText(describeMiniTitleScale(s));
                    float density = Math.max(1f, a.getResources().getDisplayMetrics().density);
                    int[] b = computeMiniCompanionTitleBoundsPx(s, a.windowWidth(), density);
                    previewArt.configureLayout(
                            Math.min(b[0], a.dp(210)), b[1], false, true, true, b[2] / 1000f, true);
                    previewArt.requestLayout();
                    for (int i = 0; i < presets.length; i++) {
                        boolean sel = Math.abs(s - presets[i]) <= 6;
                        presetChips[i].setTextColor(sel ? p.accentOnFill : p.textPrimary);
                        presetChips[i].setBackground(a.bg(sel ? accent : pillBg, 999));
                    }
                };

        final Runnable persistAndApply =
                () -> {
                    int s = clampMiniTitleScale(curScale[0]);
                    a.mobilePrefs()
                            .edit()
                            .putInt(Prefs.MINI_PLAYER_ARTISTIC_TITLE_SCALE, s)
                            .apply();
                    refreshPreview.run();
                    refreshActiveMiniCompanionTitleSize(a);
                    if (onChanged != null) onChanged.run();
                };

        for (int i = 0; i < presets.length; i++) {
            final int targetScale = presets[i];
            TextView chip = a.text(presetLabels[i], 13f, p.textPrimary);
            chip.setTypeface(null, Typeface.BOLD);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setPadding(a.dp(8), a.dp(9), a.dp(8), a.dp(9));
            MobileMotion.bindPress(chip, 0.94f);
            chip.setOnClickListener(
                    v -> {
                        curScale[0] = targetScale;
                        scaleBar.setProgress(targetScale - MINI_TITLE_SCALE_MIN);
                        persistAndApply.run();
                    });
            presetChips[i] = chip;
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (i > 0) clp.leftMargin = a.dp(8);
            presetRow.addView(chip, clp);
        }
        root.addView(presetRow, new LinearLayout.LayoutParams(-1, -2));
        root.addView(scaleHdr, new LinearLayout.LayoutParams(-1, -2));

        scaleBar.setOnSeekBarChangeListener(
                new SeekBar.OnSeekBarChangeListener() {
                    @Override
                    public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                        if (!fromUser) return;
                        curScale[0] = clampMiniTitleScale(prog + MINI_TITLE_SCALE_MIN);
                        persistAndApply.run();
                    }

                    @Override
                    public void onStartTrackingTouch(SeekBar sb) {}

                    @Override
                    public void onStopTrackingTouch(SeekBar sb) {}
                });
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-1, a.dp(34));
        sbLp.bottomMargin = a.dp(4);
        root.addView(scaleBar, sbLp);

        LinearLayout axis = a.row();
        TextView aMin = a.text("80% 紧凑", 11f, p.textSecondary);
        TextView aMid = a.text("100% 标准", 11f, p.textSecondary);
        aMid.setGravity(Gravity.CENTER);
        TextView aMax = a.text("160% 超大", 11f, p.textSecondary);
        aMax.setGravity(Gravity.RIGHT);
        axis.addView(aMin, new LinearLayout.LayoutParams(0, -2, 1f));
        axis.addView(aMid, new LinearLayout.LayoutParams(0, -2, 1f));
        axis.addView(aMax, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout.LayoutParams axisLp = new LinearLayout.LayoutParams(-1, -2);
        axisLp.bottomMargin = a.dp(12);
        root.addView(axis, axisLp);

        TextView resetBtn = a.text("恢复默认（标准 · 100%）", 13f, p.textPrimary);
        resetBtn.setGravity(Gravity.CENTER);
        resetBtn.setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10));
        resetBtn.setBackground(a.bg(pillBg, 11));
        MobileMotion.bindPress(resetBtn, 0.95f);
        resetBtn.setOnClickListener(
                v -> {
                    curScale[0] = MINI_TITLE_SCALE_DEFAULT;
                    scaleBar.setProgress(MINI_TITLE_SCALE_DEFAULT - MINI_TITLE_SCALE_MIN);
                    persistAndApply.run();
                    a.toast("已恢复小窗艺术字默认大小");
                });
        root.addView(resetBtn, new LinearLayout.LayoutParams(-1, -2));

        refreshPreview.run();
        MobileBottomSheet.show(a, "小窗播放页艺术字大小", "支持快捷档位或 80%–160% 精细调节", null, null, root, true);
    }

    /**
     * Builds the seamless HarmonyOS Companion Header for inline mini-player mode:
     * </ol>
     */
    private static View buildHarmonyMiniCompanionHeader(
            final MainActivity a,
            final Cms.Site site,
            final Cms.Video video,
            final View favTopBtn) {
        final MobileTheme.Palette p = MobileTheme.of(a);
        LinearLayout wrap = a.vertical();
        wrap.setTag("ohos-mini-companion-header");
        wrap.setPadding(a.dp(16), a.dp(6), a.dp(16), a.dp(10));

        // Row 1: Editorial Title + Episode/Source Subtitle + 3 Circular Glass Orbs
        LinearLayout topRow = a.row();
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = a.vertical();
        String workTitle =
                (video != null && video.title != null && !video.title.trim().isEmpty())
                        ? video.title.trim()
                        : "正在播放";
        MobileArtisticTitleView miniArtTitle = tryCreateArtisticTitleView(a);
        if (miniArtTitle != null) {
            miniArtTitle.setTag("mini-companion-artistic-title");
            int savedMiniScale =
                    clampMiniTitleScale(
                            a.mobilePrefs()
                                    .getInt(
                                            Prefs.MINI_PLAYER_ARTISTIC_TITLE_SCALE,
                                            MINI_TITLE_SCALE_DEFAULT));
            float density = Math.max(1f, a.getResources().getDisplayMetrics().density);
            int[] miniBounds =
                    computeMiniCompanionTitleBoundsPx(savedMiniScale, a.windowWidth(), density);
            int miniMaxW = miniBounds[0];
            int miniMaxH = miniBounds[1];
            miniArtTitle.configureLayout(
                    miniMaxW,
                    miniMaxH,
                    false,
                    true,
                    true,
                    miniBounds[2] / 1000f,
                    MobileMotion.isReduced(a));
            boolean isQaFixture =
                    (site != null && "qa_fixture".equals(site.key))
                            || (video != null
                                    && video.poster != null
                                    && video.poster.startsWith("fixture://"));
            boolean scrapeOff =
                    site != null
                            && video != null
                            && MobileSeriesScrape.isScrapeDisabled(a, site, video);
            String yearStr =
                    !activeTmdbYear.isEmpty()
                            ? activeTmdbYear
                            : ((video != null && video.year != null)
                                    ? MobileClearLogoAudit.extractFourDigitYear(video.year)
                                    : activeDoubanYear);
            String areaStr =
                    !activeTmdbOriginCountries.isEmpty()
                            ? activeTmdbOriginCountries
                            : ((video != null && video.area != null)
                                    ? video.area.trim()
                                    : activeDoubanCountries);
            String genreHint =
                    (video != null && video.genre != null ? video.genre : "")
                            + " "
                            + (video != null && video.remarks != null ? video.remarks : "");
            String miniMediaType =
                    activeTmdbId > 0
                            ? (activeTmdbIsTv ? "tv" : "movie")
                            : resolveDetailMediaType(video);
            String miniDoubanId = activeDoubanIdForVideo(site, video);
            MobileClearLogoResolver.LogoRequest miniReq =
                    new MobileClearLogoResolver.LogoRequest(
                            activeTmdbId,
                            miniMediaType,
                            workTitle,
                            activeTmdbOriginalTitle,
                            yearStr,
                            preferredLanguageForDetail(a),
                            areaStr,
                            "",
                            miniDoubanId,
                            a.privateMode || isQaFixture || scrapeOff,
                            miniMaxW,
                            miniMaxH);
            miniArtTitle.bindWork(a, miniReq, workTitle, genreHint);
            titleCol.addView(miniArtTitle, new LinearLayout.LayoutParams(-2, -2));
        } else {
            TextView titleTv = a.text(workTitle, 17f, DETAIL_INK_PRIMARY);
            titleTv.setTag("mini-companion-title");
            titleTv.setTypeface(null, Typeface.BOLD);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(titleTv);
        }

        StringBuilder subSb = new StringBuilder();
        if (site != null && site.name != null && !site.name.trim().isEmpty()) {
            subSb.append(MobileDetailRoutePicker.cleanSiteDisplayName(site.name));
        }
        if (selectedEpisodeLine != null && !selectedEpisodeLine.trim().isEmpty()) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append(selectedEpisodeLine.trim());
        }
        if (selectedEpisodeIndex >= 0) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append("第 ").append(selectedEpisodeIndex + 1).append(" 集");
        }
        TextView subTv =
                a.text(
                        subSb.length() == 0 ? "小窗播放中" : subSb.toString(),
                        11.4f,
                        DETAIL_INK_SECONDARY);
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        subTv.setPadding(0, a.dp(2), 0, 0);
        titleCol.addView(subTv);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0, -2, 1f);
        tcLp.rightMargin = a.dp(10);
        topRow.addView(titleCol, tcLp);

        // Row 1 Right: Single Favorite Glass Orb (all playback/feature icons live cleanly on Row 2
        // with zero duplication against the upper 16:9 video stage)
        boolean isFaved =
                site != null
                        && video != null
                        && Favorites.contains(
                                a.prefs.getString(Prefs.FAVORITES, "[]"), site.key, video.id);
        final MobileIcons.IconView[] favOrbIconRef = {null};
        FrameLayout favOrb = new FrameLayout(a);
        favOrb.setTag("mini-companion-fav");
        favOrb.setContentDescription("收藏");
        favOrb.setBackground(detailPosterChipBg(a, isFaved, 999f));
        MobileIcons.IconView favIc =
                MobileIcons.create(
                        a,
                        isFaved ? MobileIcons.IC_HEART_FILLED : MobileIcons.IC_HEART,
                        15.5f,
                        isFaved ? 0xFFFF3B30 : DETAIL_INK_PRIMARY);
        favOrbIconRef[0] = favIc;
        favOrb.addView(
                favIc, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
        MobileMotion.bindTactilePress(favOrb, 0.92f);
        favOrb.setOnClickListener(
                v -> {
                    if (favTopBtn != null) {
                        favTopBtn.performClick();
                        a.ui.postDelayed(
                                () -> {
                                    if (site == null || video == null) return;
                                    boolean nowFaved =
                                            Favorites.contains(
                                                    a.prefs.getString(Prefs.FAVORITES, "[]"),
                                                    site.key,
                                                    video.id);
                                    if (favOrbIconRef[0] != null) {
                                        favOrbIconRef[0].setIcon(
                                                nowFaved
                                                        ? MobileIcons.IC_HEART_FILLED
                                                        : MobileIcons.IC_HEART);
                                        favOrbIconRef[0].setTint(
                                                nowFaved ? 0xFFFF3B30 : DETAIL_INK_PRIMARY);
                                    }
                                    favOrb.setBackground(detailPosterChipBg(a, nowFaved, 999f));
                                },
                                120L);
                    }
                });
        topRow.addView(favOrb, new LinearLayout.LayoutParams(a.dp(34), a.dp(34)));

        wrap.addView(topRow, new LinearLayout.LayoutParams(-1, -2));

        // Row 2: Compact Icon-Only Companion Action Bar (zero text-pill bloat, zero overlap with
        // upper stage's [收起 / 静音 / 播控 / 全屏]):
        // [弹幕] [倍速] [字幕] [短剧竖屏] [悬浮小窗] [投屏] [播放设置]
        LinearLayout ctrlBar = a.row();
        ctrlBar.setTag("detail-mini-control-bar");
        ctrlBar.setGravity(Gravity.CENTER_VERTICAL);
        int orbSize = a.dp(36);
        int orbGap = a.dp(8);

        // 1. Danmaku Icon Orb (tap: toggle on/off; long-press: Danmaku settings)
        final boolean[] dmOn = {a.prefs.getBoolean(Prefs.DANMAKU_DEFAULT, true)};
        FrameLayout dmOrb = new FrameLayout(a);
        dmOrb.setTag("mini-companion-danmaku");
        dmOrb.setContentDescription(dmOn[0] ? "弹幕已开（点按关闭，长按设置）" : "弹幕已关（点按开启，长按设置）");
        dmOrb.setBackground(detailPosterChipBg(a, dmOn[0], 999f));
        final MobileIcons.IconView dmIc =
                MobileIcons.create(
                        a,
                        MobileIcons.IC_DANMAKU,
                        16f,
                        dmOn[0] ? DETAIL_INK_ACCENT : DETAIL_INK_SECONDARY);
        dmOrb.addView(dmIc, new FrameLayout.LayoutParams(a.dp(16), a.dp(16), Gravity.CENTER));
        MobileMotion.bindTactilePress(dmOrb, 0.92f);
        dmOrb.setOnClickListener(
                v -> {
                    dmOn[0] = !dmOn[0];
                    a.prefs.edit().putBoolean(Prefs.DANMAKU_DEFAULT, dmOn[0]).apply();
                    dmIc.setTint(dmOn[0] ? DETAIL_INK_ACCENT : DETAIL_INK_SECONDARY);
                    dmOrb.setBackground(detailPosterChipBg(a, dmOn[0], 999f));
                    dmOrb.setContentDescription(dmOn[0] ? "弹幕已开（点按关闭，长按设置）" : "弹幕已关（点按开启，长按设置）");
                    a.toast(dmOn[0] ? "已开启弹幕" : "已关闭弹幕");
                });
        dmOrb.setOnLongClickListener(
                v -> {
                    DanmuSettingsPanel.showDialog(a, false, null);
                    return true;
                });
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(orbSize, orbSize);
        c1.rightMargin = orbGap;
        ctrlBar.addView(dmOrb, c1);

        // 2. Speed Icon Orb (highlights in accent when speed != 1.0x)
        float curSp =
                PlayerSpeedSliderMath.clampAndQuantize(
                        a.prefs.getFloat(Prefs.PLAY_SPEED, PlayerSpeedSliderMath.DEFAULT_SPEED));
        boolean spModified = Math.abs(curSp - PlayerSpeedSliderMath.DEFAULT_SPEED) > 0.01f;
        FrameLayout speedOrb = new FrameLayout(a);
        speedOrb.setTag("mini-companion-speed");
        speedOrb.setContentDescription("播放倍速 " + PlayerSpeedSliderMath.formatSpeed(curSp));
        speedOrb.setBackground(detailPosterChipBg(a, spModified, 999f));
        final MobileIcons.IconView speedIc =
                MobileIcons.create(
                        a,
                        MobileIcons.IC_SPEED,
                        16f,
                        spModified ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
        speedOrb.addView(speedIc, new FrameLayout.LayoutParams(a.dp(16), a.dp(16), Gravity.CENTER));
        MobileMotion.bindTactilePress(speedOrb, 0.92f);
        speedOrb.setOnClickListener(
                v -> {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        a.inlinePlayer.showSpeedQuickPicker(
                                () -> {
                                    float nextSp =
                                            PlayerSpeedSliderMath.clampAndQuantize(
                                                    a.prefs.getFloat(
                                                            Prefs.PLAY_SPEED,
                                                            PlayerSpeedSliderMath.DEFAULT_SPEED));
                                    boolean mod =
                                            Math.abs(nextSp - PlayerSpeedSliderMath.DEFAULT_SPEED)
                                                    > 0.01f;
                                    speedIc.setTint(mod ? DETAIL_INK_ACCENT : DETAIL_INK_PRIMARY);
                                    speedOrb.setBackground(detailPosterChipBg(a, mod, 999f));
                                    speedOrb.setContentDescription(
                                            "播放倍速 " + PlayerSpeedSliderMath.formatSpeed(nextSp));
                                });
                    }
                });
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(orbSize, orbSize);
        c2.rightMargin = orbGap;
        ctrlBar.addView(speedOrb, c2);

        // 3. Subtitle Icon Orb
        FrameLayout subOrb = new FrameLayout(a);
        subOrb.setTag("mini-companion-subtitle");
        subOrb.setContentDescription("字幕样式与调校");
        subOrb.setBackground(detailPosterChipBg(a, false, 999f));
        MobileIcons.IconView subIc =
                MobileIcons.create(a, MobileIcons.IC_SUBTITLE, 16f, DETAIL_INK_PRIMARY);
        subOrb.addView(subIc, new FrameLayout.LayoutParams(a.dp(16), a.dp(16), Gravity.CENTER));
        MobileMotion.bindTactilePress(subOrb, 0.92f);
        subOrb.setOnClickListener(
                v -> {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        a.inlinePlayer.showSubtitleQuickSheet();
                    }
                });
        LinearLayout.LayoutParams c3 = new LinearLayout.LayoutParams(orbSize, orbSize);
        c3.rightMargin = orbGap;
        ctrlBar.addView(subOrb, c3);

        // 4. Short Drama Portrait Mode Icon Orb
        FrameLayout shortOrb = new FrameLayout(a);
        shortOrb.setTag("mini-companion-short");
        shortOrb.setContentDescription("短剧竖屏模式");
        shortOrb.setBackground(detailPosterChipBg(a, false, 999f));
        MobileIcons.IconView sdIc =
                MobileIcons.create(a, MobileIcons.IC_SHORT_DRAMA, 15.5f, DETAIL_INK_PRIMARY);
        shortOrb.addView(
                sdIc, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
        MobileMotion.bindTactilePress(shortOrb, 0.92f);
        shortOrb.setOnClickListener(
                v -> {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        a.inlinePlayer.expandToShortDramaMode();
                    }
                });
        LinearLayout.LayoutParams c4 = new LinearLayout.LayoutParams(orbSize, orbSize);
        c4.rightMargin = orbGap;
        ctrlBar.addView(shortOrb, c4);

        // 5. Floating Mini Window (PiP) Icon Orb
        FrameLayout pipOrb = new FrameLayout(a);
        pipOrb.setTag("mini-companion-pip");
        pipOrb.setContentDescription("切换悬浮小窗");
        pipOrb.setBackground(detailPosterChipBg(a, false, 999f));
        MobileIcons.IconView pipIc =
                MobileIcons.create(a, MobileIcons.IC_PIP, 15.5f, DETAIL_INK_PRIMARY);
        pipOrb.addView(
                pipIc, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
        MobileMotion.bindTactilePress(pipOrb, 0.92f);
        pipOrb.setOnClickListener(
                v -> {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        if (!a.inlinePlayer.shrinkToFloatingMiniPlayer()) {
                            a.toast("视频画面就绪后即可切换悬浮小窗");
                        }
                    }
                });
        LinearLayout.LayoutParams c5 = new LinearLayout.LayoutParams(orbSize, orbSize);
        c5.rightMargin = orbGap;
        ctrlBar.addView(pipOrb, c5);

        // 6. Cast Icon Orb (hidden in private mode / cast target mode)
        if (!a.privateMode && !a.isCast()) {
            FrameLayout castOrb = new FrameLayout(a);
            castOrb.setTag("mini-companion-cast");
            castOrb.setContentDescription("投屏到电视");
            castOrb.setBackground(detailPosterChipBg(a, false, 999f));
            MobileIcons.IconView castIc =
                    MobileIcons.create(
                            a, MobileInlinePlayer.COMPANION_ICON_CAST, 15.5f, DETAIL_INK_PRIMARY);
            castOrb.addView(
                    castIc, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
            MobileMotion.bindTactilePress(castOrb, 0.92f);
            castOrb.setOnClickListener(
                    v -> {
                        if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                            a.inlinePlayer.castActiveEpisode();
                        }
                    });
            LinearLayout.LayoutParams c6 = new LinearLayout.LayoutParams(orbSize, orbSize);
            c6.rightMargin = orbGap;
            ctrlBar.addView(castOrb, c6);
        }

        // 7. More Playback Settings Icon Orb
        FrameLayout cfgOrb = new FrameLayout(a);
        cfgOrb.setTag("mini-companion-more");
        cfgOrb.setContentDescription("播放设置");
        cfgOrb.setBackground(detailPosterChipBg(a, false, 999f));
        MobileIcons.IconView cfgIc =
                MobileIcons.create(a, MobileIcons.IC_SLIDERS, 15.5f, DETAIL_INK_PRIMARY);
        cfgOrb.addView(
                cfgIc, new FrameLayout.LayoutParams(a.dp(15.5f), a.dp(15.5f), Gravity.CENTER));
        MobileMotion.bindTactilePress(cfgOrb, 0.92f);
        cfgOrb.setOnClickListener(
                v -> {
                    if (a.inlinePlayer != null && !isInlinePlayerClosed(a.inlinePlayer)) {
                        a.inlinePlayer.showInlineMoreSheet();
                    }
                });
        ctrlBar.addView(cfgOrb, new LinearLayout.LayoutParams(orbSize, orbSize));

        HorizontalScrollView ctrlScroll = new HorizontalScrollView(a);
        ctrlScroll.setHorizontalScrollBarEnabled(false);
        ctrlScroll.setClipToPadding(false);
        ctrlScroll.addView(ctrlBar);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-1, -2);
        cbLp.topMargin = a.dp(10);
        wrap.addView(ctrlScroll, cbLp);

        View sep = new View(a);
        sep.setBackgroundColor(p.hairline);
        LinearLayout.LayoutParams sepLp =
                new LinearLayout.LayoutParams(-1, MobileTheme.hairlinePx(a));
        sepLp.topMargin = a.dp(10);
        wrap.addView(sep, sepLp);

        return wrap;
    }
}
