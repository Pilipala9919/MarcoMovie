package com.pilipala.marcomovie;

import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Lazy on-demand Official Web Live Source player ({@code MobileWebLivePlayer}).
 *
 * <p>Designed for official broadcast HTML5/MSE ({@code blob:}) web live channels ({@code
 * webview://}, {@code web://}, {@code #webview}, {@code playerType=webview}, or {@code .html} web
 * live pages in M3U/TXT/JSON playlists):
 *
 * <ul>
 *   <li><b>Inline Live Preview &amp; Seamless Same-WebView Fullscreen Handoff</b>: Selecting a web
 *       live channel on {@link MobileLivePage} plays immediately inside the 16:9 inline preview
 *       stage; tapping Fullscreen hands over the EXACT SAME warm {@code WebView} instance to
 *       fullscreen with zero reload delay, and pressing Back can hand it back to inline preview.
 *   <li><b>Opaque Black Curtain &amp; Sub-Resource Acceleration</b>: An opaque black curtain covers
 *       the WebView until the first real decoded video frame fires {@code onVideoPlaying}; early
 *       non-video DOM hiding CSS is injected on {@code onPageStarted}, and non-essential images,
 *       web fonts, and telemetry/analytics scripts are intercepted so raw website loading chrome is
 *       never visible and startup is significantly faster.
 *   <li><b>Zero Memory Residue</b>: Allocates 0 WebView instances unless a web live channel is
 *       actually opened; detaches on frame 0 and tears down asynchronously on exit or tab leave.
 * </ul>
 */
final class MobileWebLivePlayer {
    static final String DESKTOP_BROADCAST_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36";

    private static final Pattern DIRECT_STREAM_EXT =
            Pattern.compile(
                    "(?i).*\\.(m3u8|m3u|flv|ts|m2ts|mpd|mp4|mkv|webm|mov|avi|aac|mp3|m4a)([?&#].*)?$");
    private static final Pattern HTML_LIVE_PAGE_EXT =
            Pattern.compile("(?i)^https?://[^\\s]+\\.s?html?([?#].*)?$");
    private static final Pattern FONT_ASSET_EXT =
            Pattern.compile("(?i).*\\.(?:woff2?|ttf|otf|eot)$");
    private static final Pattern IMAGE_ASSET_EXT =
            Pattern.compile("(?i).*\\.(?:png|jpe?g|gif|webp|bmp|ico|svg|avif)$");
    private static final Pattern TRACKER_SUBRESOURCE_PATTERN =
            Pattern.compile(
                    "(?i)(?:^|//|[^a-z0-9])(?:"
                            + "hm\\.baidu\\.com|cnzz\\.com|s\\d+\\.cnzz\\.com|"
                            + "google-analytics\\.com|googletagmanager\\.com|doubleclick\\.net|"
                            + "googlesyndication\\.com|umeng\\.com|sensorsdata|"
                            + "growingio|talkingdata|51\\.la|pos\\.baidu\\.com|cpro\\.baidu\\.com|"
                            + "s\\.union\\.360\\.cn|log\\.mmstat\\.com|beacon\\.|"
                            + "/analytics(?:/|\\.|\\?|$)|/telemetry(?:/|\\.|\\?|$)|"
                            + "/pv\\.gif|/collect\\?|/stat\\.js|/report\\?|/track(?:ing)?\\.)");
    private static final Pattern DISGUISED_MEDIA_OR_AUTH_HINT =
            Pattern.compile(
                    "(?i)(?:m3u8|\\.ts(?:[?&#]|$)|segment|chunk|frag|hls|dash|media|stream|"
                            + "captcha|verify|vcode|qrcode|qr_|auth)");

    private static Session activeSession;
    private static WebLiveHandoff pendingFullscreenHandoff;
    private static WebLiveHandoff pendingReturnHandoff;

    private MobileWebLivePlayer() {}

    // =========================================================================
    // 1. Pure-JVM Classifier, Sub-Resource Filter, Early Hide & Isolation JS
    // =========================================================================

    static boolean isWebLiveScheme(String rawUrl) {
        return LiveQualityPolicy.isWebLiveScheme(rawUrl);
    }

    static boolean isWebLiveOptionMap(Map<String, String> opts) {
        return LiveQualityPolicy.isWebLiveOptionMap(opts);
    }

    static boolean isWebLiveStream(
            String rawUrl, Map<String, String> streamOptions, Map<String, String> channelOptions) {
        return LiveQualityPolicy.isWebLiveStream(rawUrl, streamOptions, channelOptions);
    }

    static boolean isWebLiveStream(LiveCatalog.Channel channel, LiveCatalog.Stream stream) {
        if (stream == null) return false;
        return isWebLiveStream(
                stream.url, stream.options, channel != null ? channel.options : null);
    }

    /**
     * Unwraps {@code webview://https://…/live}, {@code webview://host/path}, {@code web://…/live},
     * and {@code #webview} markers into a clean {@code http(s)://} page URL.
     */
    static String unwrapTargetHttpUrl(String rawUrl) {
        return LiveQualityPolicy.unwrapWebLiveHttpUrl(rawUrl);
    }

    static String resolveEffectiveUserAgent(Map<String, String> headers) {
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if ("User-Agent".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                    String ua = e.getValue().trim();
                    if (!ua.isEmpty()
                            && !ua.equals(Cms.USER_AGENT)
                            && !ua.toLowerCase(Locale.ROOT).startsWith("okhttp/")
                            && !ua.toLowerCase(Locale.ROOT).startsWith("lavf/")) {
                        return ua;
                    }
                }
            }
        }
        return DESKTOP_BROADCAST_UA;
    }

    /**
     * Pure-JVM sub-resource acceleration filter: blocks non-essential images, web fonts, ads, and
     * analytics/telemetry beacons that slow web live page startup by 3–7s while preserving the main
     * document, JavaScript/CSS/WASM player bundles, XHR/API endpoints, media playlists/segments,
     * and disguised HLS segments or verification images.
     */
    static boolean shouldBlockNonEssentialSubResource(
            String requestUrl, String pageUrl, boolean isForMainFrame, List<String> adHosts) {
        if (isForMainFrame || requestUrl == null) return false;
        String u = requestUrl.trim();
        if (u.isEmpty()) return false;
        String lower = u.toLowerCase(Locale.ROOT);
        if (lower.startsWith("blob:")
                || lower.startsWith("data:")
                || lower.startsWith("about:")
                || lower.startsWith("javascript:")) {
            return false;
        }
        if (WebResolver.isBlockedAdUrl(u, adHosts)) {
            return true;
        }
        if (TRACKER_SUBRESOURCE_PATTERN.matcher(u).find()) {
            return true;
        }
        String pathOnly = lower;
        int q = pathOnly.indexOf('?');
        if (q >= 0) pathOnly = pathOnly.substring(0, q);
        int h = pathOnly.indexOf('#');
        if (h >= 0) pathOnly = pathOnly.substring(0, h);
        if (FONT_ASSET_EXT.matcher(pathOnly).matches()) {
            return true;
        }
        if (IMAGE_ASSET_EXT.matcher(pathOnly).matches()) {
            return !DISGUISED_MEDIA_OR_AUTH_HINT.matcher(u).find();
        }
        return false;
    }

    /**
     * Ultra-early DOM blackout stylesheet injected in {@code onPageStarted} and early {@code
     * onProgressChanged}. Keeps layout &amp; JS player initialization alive (via {@code opacity:0}
     * rather than {@code display:none} on wrapper ancestors) while hiding all non-video web chrome,
     * headers, sidebars, comments, banners, and promotional popups before first paint.
     */
    static String buildEarlyHideNonVideoDomJs() {
        return "(function(){try{var d=document;var root=d.head||d.documentElement;"
                + "if(!root)return;var st=d.getElementById('__mm_weblive_early_hide');"
                + "if(!st){st=d.createElement('style');st.id='__mm_weblive_early_hide';root.appendChild(st);}"
                + "st.textContent='html,body{background:#000!important;margin:0!important;padding:0!important;overflow:hidden!important;width:100vw!important;height:100vh!important;color:transparent!important;}'"
                + "+'body:not(.__mm_interactive_web)>*:not(script):not(style){opacity:0!important;pointer-events:none!important;}'"
                + "+'video,video.__mm_primary_live,iframe{opacity:1!important;}'+'body:not(.__mm_interactive_web)"
                + " header,body:not(.__mm_interactive_web) nav,body:not(.__mm_interactive_web)"
                + " footer,body:not(.__mm_interactive_web)"
                + " aside,'+'body:not(.__mm_interactive_web)"
                + " [class*=\"banner\"],body:not(.__mm_interactive_web)"
                + " [class*=\"advert\"],body:not(.__mm_interactive_web)"
                + " [class*=\"ad-\"],'+'body:not(.__mm_interactive_web)"
                + " [class*=\"comment\"],body:not(.__mm_interactive_web)"
                + " [class*=\"chat\"],body:not(.__mm_interactive_web)"
                + " [class*=\"recommend\"],'+'body:not(.__mm_interactive_web)"
                + " [class*=\"sidebar\"],body:not(.__mm_interactive_web)"
                + " [class*=\"download\"],body:not(.__mm_interactive_web)"
                + " [class*=\"app-guide\"]{display:none!important;}';}catch(e){}})();";
    }

    /**
     * Builds the idempotent DOM {@code <video>} Cinema Isolation &amp; Autoplay script injected
     * into official web live pages. Supports HTML5 MSE ({@code blob:}) players, accessible
     * same-origin {@code <iframe>} players, instant {@code MutationObserver} capture, and
     * first-frame {@code requestVideoFrameCallback} confirmation before lifting the black curtain.
     */
    static String buildCinemaVideoIsolationJs(boolean requestUnmute, boolean interactiveMode) {
        String pointerRule = interactiveMode ? "auto" : "none";
        String interactiveFlag = interactiveMode ? "true" : "false";
        String unmuteFlag = requestUnmute ? "true" : "false";
        return "(function(){try{"
                + "var d=document;"
                + "var root=d.head||d.documentElement;"
                + "if(d.body){if("
                + interactiveFlag
                + "){d.body.classList.add('__mm_interactive_web');}else{d.body.classList.remove('__mm_interactive_web');}}var"
                + " st=d.getElementById('__mm_weblive_style');"
                + "if(!st&&root){st=d.createElement('style');st.id='__mm_weblive_style';root.appendChild(st);}"
                + "if(st){st.textContent='html,body{background:#000!important;margin:0!important;padding:0!important;overflow:hidden!important;width:100vw!important;height:100vh!important;}'"
                + "+'video.__mm_primary_live{position:fixed!important;inset:0!important;left:0!important;top:0!important;width:100vw!important;height:100vh!important;max-width:100vw!important;max-height:100vh!important;object-fit:contain!important;background:#000!important;opacity:1!important;visibility:visible!important;z-index:2147483646!important;transform:none!important;pointer-events:"
                + pointerRule
                + "!important;}';}function collectVideos(doc,out){if(!doc)return;try{var"
                + " vs=doc.getElementsByTagName('video');for(var"
                + " i=0;i<vs.length;i++)out.push(vs[i]);var"
                + " ifs=doc.getElementsByTagName('iframe');for(var"
                + " j=0;j<ifs.length;j++){try{if(ifs[j].contentDocument)collectVideos(ifs[j].contentDocument,out);}catch(e){}}}catch(e){}}function"
                + " reportFrame(v){if(!window.MarcoWebLive||!v)return;"
                + "if(v.readyState>=2&&!v.paused&&(v.videoWidth>0||v.currentTime>0)){"
                + "window.MarcoWebLive.onVideoPlaying(v.videoWidth||0,v.videoHeight||0,!!v.muted);}}function"
                + " isolateNow(){var list=[];collectVideos(d,list);if(!list.length){var"
                + " btns=d.querySelectorAll('.vjs-big-play-button,.prism-big-play-btn,.xgplayer-start,.dplayer-play-icon,[class*=\"play-btn\"],[class*=\"play_btn\"]');for(var"
                + " b=0;b<btns.length;b++){try{btns[b].click();}catch(e){}}return 'NO_VIDEO';}var"
                + " best=list[0],bestScore=-1;for(var k=0;k<list.length;k++){var v=list[k];var"
                + " r=v.getBoundingClientRect();var"
                + " sc=(r.width*r.height)+(v.readyState>0?500000:0)+((v.currentSrc||v.src)?250000:0)+(v.videoWidth>0?300000:0);"
                + "if(sc>bestScore){bestScore=sc;best=v;}}for(var"
                + " m=0;m<list.length;m++){if(list[m]!==best){list[m].classList.remove('__mm_primary_live');try{list[m].pause();}catch(e){}}}"
                + "best.classList.add('__mm_primary_live');"
                + "best.setAttribute('playsinline','true');best.setAttribute('webkit-playsinline','true');"
                + "best.controls="
                + interactiveFlag
                + ";var anc=best.parentElement;while(anc&&anc!==d.body&&anc!==d.documentElement){"
                + "try{anc.style.setProperty('opacity','1','important');anc.style.setProperty('visibility','visible','important');anc.style.setProperty('z-index','2147483645','important');anc.style.setProperty('overflow','visible','important');anc.style.setProperty('transform','none','important');}catch(e){}anc=anc.parentElement;}"
                + "if("
                + unmuteFlag
                + "){best.muted=false;if(best.volume<0.2)best.volume=1.0;}if(best.paused){var"
                + " p=best.play();if(p&&p.catch){p.catch(function(){best.muted=true;best.play();if(window.MarcoWebLive)window.MarcoWebLive.onMutedAutoplay();});}}"
                + "if(!best.__mmBound){best.__mmBound=true;"
                + "best.addEventListener('playing',function(){reportFrame(best);});"
                + "best.addEventListener('timeupdate',function(){if(!best.__mmFrameReported&&best.currentTime>0){best.__mmFrameReported=true;reportFrame(best);}});"
                + "best.addEventListener('waiting',function(){if(window.MarcoWebLive)window.MarcoWebLive.onVideoBuffering();});if(typeof"
                + " best.requestVideoFrameCallback==='function'){try{best.requestVideoFrameCallback(function(){best.__mmFrameReported=true;reportFrame(best);});}catch(e){}}}"
                + "if(best.readyState>=2&&!best.paused&&(best.videoWidth>0||best.currentTime>0)){reportFrame(best);}return"
                + " best.paused?'PAUSED':'PLAYING';}if(!window.__mmWebLiveObs&&typeof"
                + " MutationObserver==='function'&&d.documentElement){window.__mmWebLiveObs=new"
                + " MutationObserver(function(){if(window.__mmObsTimer)return;"
                + "window.__mmObsTimer=setTimeout(function(){window.__mmObsTimer=0;try{isolateNow();}catch(e){}},60);});"
                + "try{window.__mmWebLiveObs.observe(d.documentElement,{childList:true,subtree:true});}catch(e){}}return"
                + " isolateNow();}catch(err){return 'ERR';}})();";
    }

    // =========================================================================
    // 2. Same-WebView Handoff Container (Inline <-> Fullscreen Zero-Reload)
    // =========================================================================

    static final class WebLiveHandoff {
        final WebView webView;
        final LiveCatalog.Source source;
        final LiveCatalog.Channel channel;
        final LiveCatalog.Stream stream;
        final String pageUrl;
        final Map<String, String> requestHeaders;
        final boolean videoPlayingObserved;
        final int videoWidth;
        final int videoHeight;
        final boolean muted;
        final String sniffedDirectStreamUrl;
        final Map<String, String> sniffedDirectHeaders;
        private boolean consumed;
        private boolean destroyed;

        WebLiveHandoff(
                WebView webView,
                LiveCatalog.Source source,
                LiveCatalog.Channel channel,
                LiveCatalog.Stream stream,
                String pageUrl,
                Map<String, String> requestHeaders,
                boolean videoPlayingObserved,
                int videoWidth,
                int videoHeight,
                boolean muted,
                String sniffedDirectStreamUrl,
                Map<String, String> sniffedDirectHeaders) {
            this.webView = webView;
            this.source = source;
            this.channel = channel;
            this.stream = stream;
            this.pageUrl = pageUrl == null ? "" : pageUrl;
            this.requestHeaders =
                    requestHeaders != null
                            ? new LinkedHashMap<>(requestHeaders)
                            : new LinkedHashMap<>();
            this.videoPlayingObserved = videoPlayingObserved;
            this.videoWidth = videoWidth;
            this.videoHeight = videoHeight;
            this.muted = muted;
            this.sniffedDirectStreamUrl =
                    sniffedDirectStreamUrl == null ? "" : sniffedDirectStreamUrl;
            this.sniffedDirectHeaders =
                    sniffedDirectHeaders != null
                            ? new LinkedHashMap<>(sniffedDirectHeaders)
                            : new LinkedHashMap<>();
        }

        boolean matchesUrl(String targetPageUrl) {
            return !destroyed
                    && !consumed
                    && webView != null
                    && targetPageUrl != null
                    && !targetPageUrl.isEmpty()
                    && targetPageUrl.equals(pageUrl);
        }

        void markConsumed() {
            consumed = true;
        }

        void destroyIfUnused(MainActivity a) {
            if (consumed || destroyed) return;
            destroyed = true;
            destroyWebViewFast(a, webView);
        }
    }

    static void setPendingFullscreenHandoff(WebLiveHandoff handoff) {
        WebLiveHandoff old = pendingFullscreenHandoff;
        pendingFullscreenHandoff = handoff;
        if (old != null && old != handoff) {
            old.destroyIfUnused(null);
        }
    }

    static WebLiveHandoff consumePendingFullscreenHandoff(String pageUrl) {
        WebLiveHandoff h = pendingFullscreenHandoff;
        if (h == null) return null;
        if (h.matchesUrl(pageUrl)) {
            pendingFullscreenHandoff = null;
            h.markConsumed();
            return h;
        }
        pendingFullscreenHandoff = null;
        h.destroyIfUnused(null);
        return null;
    }

    static boolean hasPendingReturnHandoff() {
        WebLiveHandoff h = pendingReturnHandoff;
        return h != null && !h.destroyed && !h.consumed && h.webView != null;
    }

    static boolean hasPendingReturnHandoff(String pageUrl) {
        WebLiveHandoff h = pendingReturnHandoff;
        return h != null && h.matchesUrl(pageUrl);
    }

    static void setPendingReturnHandoff(WebLiveHandoff handoff) {
        WebLiveHandoff old = pendingReturnHandoff;
        pendingReturnHandoff = handoff;
        if (old != null && old != handoff) {
            old.destroyIfUnused(null);
        }
    }

    static WebLiveHandoff consumePendingReturnHandoff(String pageUrl) {
        WebLiveHandoff h = pendingReturnHandoff;
        if (h == null) return null;
        if (pageUrl == null || pageUrl.isEmpty() || h.matchesUrl(pageUrl)) {
            pendingReturnHandoff = null;
            h.markConsumed();
            return h;
        }
        pendingReturnHandoff = null;
        h.destroyIfUnused(null);
        return null;
    }

    static void releasePendingHandoffs() {
        WebLiveHandoff fs = pendingFullscreenHandoff;
        pendingFullscreenHandoff = null;
        if (fs != null) fs.destroyIfUnused(null);
        WebLiveHandoff ret = pendingReturnHandoff;
        pendingReturnHandoff = null;
        if (ret != null) ret.destroyIfUnused(null);
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private static WebView createConfiguredWebView(
            MainActivity a, String pageUrl, Map<String, String> requestHeaders) {
        WebView wv = new WebView(a);
        wv.setBackgroundColor(Color.BLACK);
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null);
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setBlockNetworkImage(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        if (Build.VERSION.SDK_INT >= 21) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        ws.setUserAgentString(resolveEffectiveUserAgent(requestHeaders));
        try {
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= 21) {
                cm.setAcceptThirdPartyCookies(wv, true);
            }
            if (requestHeaders != null) {
                for (Map.Entry<String, String> h : requestHeaders.entrySet()) {
                    if ("Cookie".equalsIgnoreCase(h.getKey()) && h.getValue() != null) {
                        for (String part : h.getValue().split(";")) {
                            String c = part.trim();
                            if (!c.isEmpty()) cm.setCookie(pageUrl, c);
                        }
                        if (Build.VERSION.SDK_INT >= 21) cm.flush();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return wv;
    }

    private static void reparentWebView(WebView wv, FrameLayout targetContainer) {
        if (wv == null || targetContainer == null) return;
        try {
            if (wv.getParent() instanceof ViewGroup) {
                ((ViewGroup) wv.getParent()).removeView(wv);
            }
        } catch (Throwable ignored) {
        }
        targetContainer.addView(wv, new FrameLayout.LayoutParams(-1, -1));
    }

    private static void fadeOutBlackCurtain(final View curtain) {
        if (curtain == null || curtain.getVisibility() != View.VISIBLE) return;
        curtain.animate().cancel();
        curtain.animate()
                .alpha(0f)
                .setDuration(220L)
                .setInterpolator(MotionTokens.createDecelerateInterpolator())
                .withEndAction(
                        () -> {
                            curtain.setVisibility(View.GONE);
                            curtain.setAlpha(1f);
                        })
                .start();
    }

    private static void snapBlackCurtainOpaque(View curtain) {
        if (curtain == null) return;
        curtain.animate().cancel();
        curtain.setAlpha(1f);
        curtain.setVisibility(View.VISIBLE);
    }

    private static void destroyWebViewFast(MainActivity a, final WebView doomed) {
        if (doomed == null) return;
        try {
            if (doomed.getParent() instanceof ViewGroup) {
                ((ViewGroup) doomed.getParent()).removeView(doomed);
            }
            doomed.onPause();
        } catch (Throwable ignored) {
        }
        Runnable cleanup =
                () -> {
                    try {
                        doomed.stopLoading();
                        doomed.setWebChromeClient(null);
                        doomed.setWebViewClient(null);
                        doomed.removeJavascriptInterface("MarcoWebLive");
                        doomed.loadUrl("about:blank");
                        doomed.clearHistory();
                        doomed.destroy();
                    } catch (Throwable ignored) {
                    }
                };
        if (a != null && a.ui != null) {
            a.ui.postDelayed(cleanup, 160L);
        } else {
            cleanup.run();
        }
    }

    // =========================================================================
    // 3. Inline 16:9 Live Preview Player (for MobileLivePage)
    // =========================================================================

    interface InlineListener {
        void onVideoPlaying(int width, int height, boolean muted);

        void onBuffering();

        void onStageTapForFullscreen();

        void onError(String message);
    }

    static final class InlinePreview {
        final MainActivity a;
        final LiveCatalog.Source source;
        final LiveCatalog.Channel channel;
        final LiveCatalog.Stream stream;
        final String pageUrl;
        final Map<String, String> requestHeaders = new LinkedHashMap<>();
        final InlineListener listener;

        final FrameLayout root;
        final FrameLayout webContainer;
        final View blackCurtain;
        final TextView unmutePill;

        WebView webView;
        boolean closed;
        boolean handedOff;
        boolean videoPlayingObserved;
        int videoWidth;
        int videoHeight;
        boolean mutedObserved;
        volatile String sniffedDirectStreamUrl = "";
        final Map<String, String> sniffedDirectHeaders = new LinkedHashMap<>();

        private final Runnable isolationHeartbeatTask =
                new Runnable() {
                    @Override
                    public void run() {
                        if (closed || handedOff || a.isFinishing() || webView == null) return;
                        injectEarlyHideJs();
                        injectIsolationJs();
                        a.ui.postDelayed(this, videoPlayingObserved ? 2200L : 550L);
                    }
                };

        InlinePreview(
                MainActivity a,
                LiveCatalog.Source source,
                LiveCatalog.Channel channel,
                LiveCatalog.Stream stream,
                String pageUrl,
                InlineListener listener) {
            this.a = a;
            this.source = source;
            this.channel = channel;
            this.stream = stream;
            this.pageUrl = pageUrl;
            this.listener = listener;
            if (stream != null && stream.headers != null) {
                this.requestHeaders.putAll(stream.headers);
            }

            root = new FrameLayout(a);
            root.setTag("mobile-web-live-inline-stage");
            root.setBackgroundColor(Color.BLACK);

            webContainer = new FrameLayout(a);
            webContainer.setBackgroundColor(Color.BLACK);
            root.addView(webContainer, new FrameLayout.LayoutParams(-1, -1));

            // Opaque black curtain stays solidly on top of WebView until onVideoPlaying fires.
            blackCurtain = new View(a);
            blackCurtain.setTag("web-live-black-curtain");
            blackCurtain.setBackgroundColor(Color.BLACK);
            root.addView(blackCurtain, new FrameLayout.LayoutParams(-1, -1));

            // Touch shield routes taps on the 16:9 preview cleanly into fullscreen handoff
            // instead of clicking random hidden web page links.
            View touchShield = new View(a);
            touchShield.setBackgroundColor(Color.TRANSPARENT);
            touchShield.setOnClickListener(
                    v -> {
                        if (!closed && !handedOff && this.listener != null) {
                            this.listener.onStageTapForFullscreen();
                        }
                    });
            root.addView(touchShield, new FrameLayout.LayoutParams(-1, -1));

            unmutePill = a.text("点击开启声音", 11.5f, Color.WHITE);
            unmutePill.setTypeface(null, Typeface.BOLD);
            unmutePill.setPadding(a.dp(11), a.dp(5), a.dp(11), a.dp(5));
            unmutePill.setBackground(MobileTheme.accentPillBg(a, 999));
            unmutePill.setVisibility(View.GONE);
            MobileMotion.bindPress(unmutePill, 0.94f);
            unmutePill.setOnClickListener(
                    v -> {
                        unmutePill.setVisibility(View.GONE);
                        mutedObserved = false;
                        if (webView != null && Build.VERSION.SDK_INT >= 19) {
                            webView.evaluateJavascript(
                                    "(function(){var vs=document.querySelectorAll('video');for(var"
                                            + " i=0;i<vs.length;i++){vs[i].muted=false;vs[i].volume=1.0;vs[i].play();}})();",
                                    null);
                        }
                    });
            FrameLayout.LayoutParams umLp =
                    new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            umLp.topMargin = a.dp(10);
            umLp.rightMargin = a.dp(10);
            root.addView(unmutePill, umLp);
        }

        View getView() {
            return root;
        }

        boolean matchesUrl(String targetPageUrl) {
            return !closed
                    && !handedOff
                    && webView != null
                    && targetPageUrl != null
                    && targetPageUrl.equals(pageUrl);
        }

        @android.annotation.SuppressLint("AddJavascriptInterface")
        void start() {
            WebLiveHandoff adopted = consumePendingReturnHandoff(pageUrl);
            if (adopted != null && adopted.webView != null) {
                webView = adopted.webView;
                videoPlayingObserved = adopted.videoPlayingObserved;
                videoWidth = adopted.videoWidth;
                videoHeight = adopted.videoHeight;
                mutedObserved = adopted.muted;
                sniffedDirectStreamUrl = adopted.sniffedDirectStreamUrl;
                synchronized (sniffedDirectHeaders) {
                    sniffedDirectHeaders.clear();
                    sniffedDirectHeaders.putAll(adopted.sniffedDirectHeaders);
                }
                bindWebViewClients(webView);
                reparentWebView(webView, webContainer);
                try {
                    webView.onResume();
                } catch (Throwable ignored) {
                }
                if (videoPlayingObserved) {
                    blackCurtain.setVisibility(View.GONE);
                    if (mutedObserved) unmutePill.setVisibility(View.VISIBLE);
                    if (listener != null) {
                        listener.onVideoPlaying(videoWidth, videoHeight, mutedObserved);
                    }
                } else {
                    snapBlackCurtainOpaque(blackCurtain);
                }
                injectEarlyHideJs();
                injectIsolationJs();
                a.ui.postDelayed(isolationHeartbeatTask, 450L);
                return;
            }

            try {
                webView = createConfiguredWebView(a, pageUrl, requestHeaders);
                bindWebViewClients(webView);
                webContainer.addView(webView, new FrameLayout.LayoutParams(-1, -1));
                snapBlackCurtainOpaque(blackCurtain);
                if (requestHeaders.isEmpty()) {
                    webView.loadUrl(pageUrl);
                } else {
                    webView.loadUrl(pageUrl, requestHeaders);
                }
                a.ui.postDelayed(isolationHeartbeatTask, 350L);
            } catch (Throwable err) {
                AppLog.w("MobileWebLivePlayer", "Inline WebView unavailable", err);
                destroyFast();
                if (listener != null) {
                    listener.onError("当前系统缺少 WebView 组件");
                }
            }
        }

        @android.annotation.SuppressLint("AddJavascriptInterface")
        private void bindWebViewClients(WebView wv) {
            Cms.Config cfg = a.config;
            final List<String> adHosts = cfg != null ? cfg.ads : Collections.<String>emptyList();
            final List<Cms.SniffRule> sniffRules =
                    cfg != null ? cfg.rules : Collections.<Cms.SniffRule>emptyList();

            try {
                wv.removeJavascriptInterface("MarcoWebLive");
            } catch (Throwable ignored) {
            }
            wv.addJavascriptInterface(new InlineJsBridge(), "MarcoWebLive");
            wv.setWebChromeClient(
                    new WebChromeClient() {
                        @Override
                        public void onProgressChanged(WebView view, int newProgress) {
                            if (closed || handedOff) return;
                            if (newProgress >= 15 && newProgress <= 75) {
                                injectEarlyHideJs();
                            }
                            if (newProgress >= 55 && !videoPlayingObserved) {
                                injectIsolationJs();
                            }
                        }
                    });
            wv.setWebViewClient(
                    new WebViewClient() {
                        @Override
                        public WebResourceResponse shouldInterceptRequest(
                                WebView view, WebResourceRequest request) {
                            String u =
                                    request != null && request.getUrl() != null
                                            ? request.getUrl().toString()
                                            : "";
                            boolean mainFrame =
                                    Build.VERSION.SDK_INT >= 21
                                            && request != null
                                            && request.isForMainFrame();
                            if (!u.isEmpty()) {
                                if (!mainFrame
                                        && sniffedDirectStreamUrl.isEmpty()
                                        && !u.startsWith("blob:")
                                        && WebResolver.isMedia(u, pageUrl, sniffRules)) {
                                    sniffedDirectStreamUrl = u;
                                    synchronized (sniffedDirectHeaders) {
                                        sniffedDirectHeaders.clear();
                                        sniffedDirectHeaders.putAll(requestHeaders);
                                        if (request.getRequestHeaders() != null) {
                                            sniffedDirectHeaders.putAll(
                                                    request.getRequestHeaders());
                                        }
                                        if (!sniffedDirectHeaders.containsKey("Referer")) {
                                            sniffedDirectHeaders.put("Referer", pageUrl);
                                        }
                                    }
                                    return null;
                                }
                                if (shouldBlockNonEssentialSubResource(
                                        u, pageUrl, mainFrame, adHosts)) {
                                    return new WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            new ByteArrayInputStream(new byte[0]));
                                }
                            }
                            return null;
                        }

                        @Override
                        public boolean shouldOverrideUrlLoading(
                                WebView view, WebResourceRequest request) {
                            String u =
                                    request != null && request.getUrl() != null
                                            ? request.getUrl().toString()
                                            : "";
                            return !Cms.isHttp(u);
                        }

                        @Override
                        public void onPageStarted(WebView view, String url, Bitmap favicon) {
                            if (closed || handedOff) return;
                            if (!videoPlayingObserved) {
                                snapBlackCurtainOpaque(blackCurtain);
                            }
                            injectEarlyHideJs();
                        }

                        @Override
                        public void onPageFinished(WebView view, String url) {
                            if (closed || handedOff) return;
                            injectEarlyHideJs();
                            injectIsolationJs();
                        }

                        @Override
                        public boolean onRenderProcessGone(
                                WebView view, RenderProcessGoneDetail detail) {
                            if (!closed && !handedOff) {
                                a.ui.post(
                                        () -> {
                                            if (!closed && !handedOff && listener != null) {
                                                listener.onError("网页直播渲染进程已重置");
                                            }
                                        });
                            }
                            return true;
                        }
                    });
        }

        private void injectEarlyHideJs() {
            if (closed || handedOff || webView == null || Build.VERSION.SDK_INT < 19) return;
            try {
                webView.evaluateJavascript(buildEarlyHideNonVideoDomJs(), null);
            } catch (Throwable ignored) {
            }
        }

        private void injectIsolationJs() {
            if (closed || handedOff || webView == null || Build.VERSION.SDK_INT < 19) return;
            try {
                webView.evaluateJavascript(buildCinemaVideoIsolationJs(true, false), null);
            } catch (Throwable ignored) {
            }
        }

        /**
         * Detaches the live {@link WebView} WITHOUT pausing or destroying it so fullscreen {@link
         * MobileWebLivePlayer} can adopt the exact same playing instance with zero reload wait.
         */
        WebLiveHandoff detachForFullscreenHandoff() {
            if (closed || handedOff || webView == null) return null;
            handedOff = true;
            a.ui.removeCallbacks(isolationHeartbeatTask);
            WebView liveWv = webView;
            webView = null;
            try {
                if (liveWv.getParent() instanceof ViewGroup) {
                    ((ViewGroup) liveWv.getParent()).removeView(liveWv);
                }
            } catch (Throwable ignored) {
            }
            Map<String, String> sniffCopy = new LinkedHashMap<>();
            synchronized (sniffedDirectHeaders) {
                sniffCopy.putAll(sniffedDirectHeaders);
            }
            return new WebLiveHandoff(
                    liveWv,
                    source,
                    channel,
                    stream,
                    pageUrl,
                    requestHeaders,
                    videoPlayingObserved,
                    videoWidth,
                    videoHeight,
                    mutedObserved,
                    sniffedDirectStreamUrl,
                    sniffCopy);
        }

        void destroyFast() {
            if (closed) return;
            closed = true;
            a.ui.removeCallbacks(isolationHeartbeatTask);
            WebView doomed = webView;
            webView = null;
            if (!handedOff) {
                destroyWebViewFast(a, doomed);
            }
        }

        private final class InlineJsBridge {
            @JavascriptInterface
            public void onVideoPlaying(final int w, final int h, final boolean muted) {
                a.ui.post(
                        () -> {
                            if (closed || handedOff) return;
                            boolean first = !videoPlayingObserved;
                            videoPlayingObserved = true;
                            videoWidth = w;
                            videoHeight = h;
                            mutedObserved = muted;
                            fadeOutBlackCurtain(blackCurtain);
                            unmutePill.setVisibility(muted ? View.VISIBLE : View.GONE);
                            if (first && listener != null) {
                                listener.onVideoPlaying(w, h, muted);
                            }
                        });
            }

            @JavascriptInterface
            public void onMutedAutoplay() {
                a.ui.post(
                        () -> {
                            if (!closed && !handedOff) {
                                mutedObserved = true;
                                unmutePill.setVisibility(View.VISIBLE);
                            }
                        });
            }

            @JavascriptInterface
            public void onVideoBuffering() {
                a.ui.post(
                        () -> {
                            if (!closed
                                    && !handedOff
                                    && !videoPlayingObserved
                                    && listener != null) {
                                listener.onBuffering();
                            }
                        });
            }
        }
    }

    // =========================================================================
    // 4. Full-Screen Hardware WebView Cinema Session Lifecycle
    // =========================================================================

    static boolean isActive() {
        return activeSession != null && !activeSession.closed;
    }

    static boolean handleBack() {
        Session s = activeSession;
        if (s != null && !s.closed) {
            s.navigateBackInstant();
            return true;
        }
        return false;
    }

    static boolean closeActive(MainActivity a) {
        Session s = activeSession;
        activeSession = null;
        if (s != null) {
            s.teardownFast();
            releasePendingHandoffs();
            return true;
        }
        releasePendingHandoffs();
        return false;
    }

    static void open(
            final MainActivity a,
            final LiveCatalog.Source source,
            final LiveCatalog.Channel channel,
            final LiveCatalog.Stream stream) {
        if (a == null || a.isFinishing() || channel == null || stream == null) return;
        final String pageUrl = unwrapTargetHttpUrl(stream.url);
        if (pageUrl.isEmpty()) {
            a.toast("网页直播源地址无效");
            return;
        }
        MobileFloatingMiniPlayer.closeIfActive(a, true);
        // Preserve any pending fullscreen handoff prepared by MobileLivePage before closing stale
        // active fullscreen sessions.
        Session stale = activeSession;
        activeSession = null;
        if (stale != null) {
            stale.teardownFast();
        }
        if (a.player != null) {
            a.releasePlayer();
        }
        MainActivity.Screen screen =
                new MainActivity.Screen(
                        () -> {
                            Session prev = activeSession;
                            activeSession = null;
                            if (prev != null) {
                                prev.teardownFast();
                            }
                            PlaybackController.writePreFullscreenPortrait(a, a.isPortrait());
                            Session session = new Session(a, source, channel, stream, pageUrl);
                            activeSession = session;
                            session.mount();
                        });
        screen.player = true;
        if (a.current != null && a.current.player) {
            a.current = screen;
            screen.render.run();
        } else {
            a.open(screen, true);
        }
    }

    private static final class Session {
        final MainActivity a;
        final LiveCatalog.Source source;
        final LiveCatalog.Channel channel;
        final LiveCatalog.Stream stream;
        final String pageUrl;
        final Map<String, String> requestHeaders = new LinkedHashMap<>();

        FrameLayout stageRoot;
        FrameLayout webContainer;
        View blackCurtain;
        WebView webView;
        View customFullscreenView;
        WebChromeClient.CustomViewCallback customViewCallback;

        LinearLayout topHudBar;
        LinearLayout loadingPill;
        TextView loadingText;
        TextView unmutePill;
        TextView nativeUpgradePill;
        TextView interactTogglePill;
        TextView interactiveExitPill;

        boolean closed;
        boolean hudVisible = true;
        boolean interactiveWebMode = false;
        boolean userRequestedUnmute = true;
        boolean videoPlayingObserved = false;
        int videoWidth;
        int videoHeight;
        boolean mutedObserved;
        volatile String sniffedDirectStreamUrl = "";
        final Map<String, String> sniffedDirectHeaders = new LinkedHashMap<>();

        private final Runnable hideHudTask =
                () -> {
                    if (!closed && hudVisible && videoPlayingObserved && !interactiveWebMode) {
                        setHudVisible(false);
                    }
                };

        private final Runnable isolationHeartbeatTask =
                new Runnable() {
                    @Override
                    public void run() {
                        if (closed || a.isFinishing() || webView == null) return;
                        if (!interactiveWebMode) {
                            injectEarlyHideJs();
                        }
                        injectIsolationJs();
                        a.ui.postDelayed(this, videoPlayingObserved ? 2200L : 550L);
                    }
                };

        Session(
                MainActivity a,
                LiveCatalog.Source source,
                LiveCatalog.Channel channel,
                LiveCatalog.Stream stream,
                String pageUrl) {
            this.a = a;
            this.source = source;
            this.channel = channel;
            this.stream = stream;
            this.pageUrl = pageUrl;
            if (stream.headers != null) {
                this.requestHeaders.putAll(stream.headers);
            }
        }

        void mount() {
            a.applyMobileSystemBars(true);
            a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            if (a.getWindow() != null) {
                a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }

            stageRoot = new FrameLayout(a);
            stageRoot.setTag("mobile-web-live-stage");
            stageRoot.setBackgroundColor(Color.BLACK);

            webContainer = new FrameLayout(a);
            webContainer.setBackgroundColor(Color.BLACK);
            stageRoot.addView(webContainer, new FrameLayout.LayoutParams(-1, -1));

            // Opaque black curtain hides ALL raw website chrome until first real video frame.
            blackCurtain = new View(a);
            blackCurtain.setTag("web-live-black-curtain");
            blackCurtain.setBackgroundColor(Color.BLACK);
            stageRoot.addView(blackCurtain, new FrameLayout.LayoutParams(-1, -1));

            // Touch shield in TV immersion mode so single-tap toggles clean HUD instead of clicking
            // stray web links; disabled when user toggles "网页触控".
            final View touchInterceptor = new View(a);
            touchInterceptor.setBackgroundColor(Color.TRANSPARENT);
            touchInterceptor.setOnTouchListener(
                    (v, ev) -> {
                        if (interactiveWebMode) return false;
                        if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            setHudVisible(!hudVisible);
                        }
                        return true;
                    });
            stageRoot.addView(touchInterceptor, new FrameLayout.LayoutParams(-1, -1));

            buildHudOverlay();

            a.root = stageRoot;
            a.setContentView(stageRoot);
            a.watchRootLayout(stageRoot);

            initOrAdoptWebView();
            scheduleHudAutoHide();
        }

        private void buildHudOverlay() {
            MobileTheme.Palette p = MobileTheme.of(a);

            // Center loading capsule
            loadingPill = a.row();
            loadingPill.setGravity(Gravity.CENTER_VERTICAL);
            loadingPill.setPadding(a.dp(16), a.dp(10), a.dp(18), a.dp(10));
            GradientDrawable lBg = a.bg(0xD8111520, 999);
            lBg.setStroke(MobileTheme.hairlinePx(a), 0x33FFFFFF);
            loadingPill.setBackground(lBg);
            loadingText = a.text("正在连接官方网页直播：" + channel.name + " …", 13f, Color.WHITE);
            loadingText.setSingleLine(true);
            loadingText.setEllipsize(TextUtils.TruncateAt.END);
            loadingPill.addView(loadingText);
            stageRoot.addView(loadingPill, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

            // Unmute prompt capsule (shown only if browser policy forced muted autoplay)
            unmutePill = a.text("点击开启直播声音", 13f, Color.WHITE);
            unmutePill.setTypeface(null, Typeface.BOLD);
            unmutePill.setPadding(a.dp(16), a.dp(9), a.dp(16), a.dp(9));
            unmutePill.setBackground(MobileTheme.accentPillBg(a, 999));
            unmutePill.setVisibility(View.GONE);
            MobileMotion.bindPress(unmutePill, 0.94f);
            unmutePill.setOnClickListener(
                    v -> {
                        userRequestedUnmute = true;
                        mutedObserved = false;
                        unmutePill.setVisibility(View.GONE);
                        if (webView != null && Build.VERSION.SDK_INT >= 19) {
                            webView.evaluateJavascript(
                                    "(function(){var vs=document.querySelectorAll('video');for(var"
                                            + " i=0;i<vs.length;i++){vs[i].muted=false;vs[i].volume=1.0;vs[i].play();}})();",
                                    null);
                        }
                    });
            FrameLayout.LayoutParams umLp =
                    new FrameLayout.LayoutParams(
                            -2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            umLp.bottomMargin = a.dp(28);
            stageRoot.addView(unmutePill, umLp);

            // Corner pill to exit interactive web touch mode
            interactiveExitPill = a.text("完成网页操作 · 返回沉浸模式", 12f, Color.WHITE);
            interactiveExitPill.setTypeface(null, Typeface.BOLD);
            interactiveExitPill.setPadding(a.dp(14), a.dp(8), a.dp(14), a.dp(8));
            GradientDrawable exitBg = a.bg(0xE0141824, 999);
            exitBg.setStroke(a.dp(1), p.accent);
            interactiveExitPill.setBackground(exitBg);
            interactiveExitPill.setVisibility(View.GONE);
            MobileMotion.bindPress(interactiveExitPill, 0.94f);
            interactiveExitPill.setOnClickListener(v -> setInteractiveWebMode(false));
            FrameLayout.LayoutParams exLp =
                    new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            exLp.topMargin = Math.max(a.statusBarHeight(), a.dp(14)) + a.dp(6);
            exLp.rightMargin = a.dp(18);
            stageRoot.addView(interactiveExitPill, exLp);

            // Top Smoked-Glass Cinema Bar
            topHudBar = a.row();
            topHudBar.setTag("web-live-top-hud");
            topHudBar.setGravity(Gravity.CENTER_VERTICAL);
            int topPad = Math.max(a.statusBarHeight(), a.dp(12)) + a.dp(6);
            topHudBar.setPadding(a.dp(16), topPad, a.dp(16), a.dp(14));
            topHudBar.setBackground(
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xD8080A10, 0x88080A10, Color.TRANSPARENT}));

            FrameLayout backBtn = new FrameLayout(a);
            backBtn.setTag("web-live-back");
            backBtn.setContentDescription("返回");
            GradientDrawable backBg = a.bg(0x52141822, 999);
            backBg.setStroke(MobileTheme.hairlinePx(a), 0x38FFFFFF);
            backBtn.setBackground(backBg);
            MobileIcons.IconView backIc =
                    MobileIcons.create(a, MobileIcons.IC_BACK, 19f, Color.WHITE);
            backIc.setStrokeWidthUnits(2.2f);
            backBtn.addView(
                    backIc, new FrameLayout.LayoutParams(a.dp(19), a.dp(19), Gravity.CENTER));
            MobileMotion.bindPress(backBtn, 0.92f);
            backBtn.setOnClickListener(v -> navigateBackInstant());
            topHudBar.addView(backBtn, new LinearLayout.LayoutParams(a.dp(38), a.dp(38)));

            LinearLayout titleCol = a.vertical();
            LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0, -2, 1f);
            tcLp.leftMargin = a.dp(12);
            tcLp.rightMargin = a.dp(10);
            TextView titleTv = a.text(channel.name, 15.5f, Color.WHITE);
            titleTv.setTypeface(null, Typeface.BOLD);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(titleTv);

            String lineName =
                    stream.label != null && !stream.label.trim().isEmpty()
                            ? stream.label.trim()
                            : "官方网页稳定源";
            TextView subTv = a.text(lineName + " · 网页硬件直出", 11.5f, 0xCCCBD5E1);
            subTv.setSingleLine(true);
            subTv.setEllipsize(TextUtils.TruncateAt.END);
            titleCol.addView(subTv);
            topHudBar.addView(titleCol, tcLp);

            // Optional 1-tap upgrade to native Exo/MPV when direct m3u8/flv is sniffed
            nativeUpgradePill = buildHudChip("原生硬解", p.accent, true);
            nativeUpgradePill.setVisibility(View.GONE);
            nativeUpgradePill.setOnClickListener(v -> upgradeToNativePlayer());
            addHudChip(topHudBar, nativeUpgradePill);

            if (a.liveSession != null
                    && a.liveSession.channels != null
                    && a.liveSession.channels.size() > 1) {
                TextView prevChBtn = buildHudChip("上一台", Color.WHITE, false);
                prevChBtn.setOnClickListener(v -> stepChannel(-1));
                addHudChip(topHudBar, prevChBtn);

                TextView nextChBtn = buildHudChip("下一台", Color.WHITE, false);
                nextChBtn.setOnClickListener(v -> stepChannel(1));
                addHudChip(topHudBar, nextChBtn);
            }

            if (channel.streams != null && channel.streams.size() > 1) {
                int idx = Math.max(0, channel.streams.indexOf(stream));
                TextView lineChip =
                        buildHudChip(
                                "线路 " + (idx + 1) + "/" + channel.streams.size(),
                                Color.WHITE,
                                false);
                lineChip.setOnClickListener(v -> showLineSwitcher());
                addHudChip(topHudBar, lineChip);
            }

            interactTogglePill = buildHudChip("网页触控", Color.WHITE, false);
            interactTogglePill.setOnClickListener(v -> setInteractiveWebMode(true));
            addHudChip(topHudBar, interactTogglePill);

            TextView reloadChip = buildHudChip("刷新", Color.WHITE, false);
            reloadChip.setOnClickListener(
                    v -> {
                        if (webView != null) {
                            videoPlayingObserved = false;
                            snapBlackCurtainOpaque(blackCurtain);
                            loadingPill.setVisibility(View.VISIBLE);
                            loadingText.setText("正在重新加载网页直播…");
                            webView.reload();
                        }
                        scheduleHudAutoHide();
                    });
            addHudChip(topHudBar, reloadChip);

            stageRoot.addView(topHudBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        }

        private TextView buildHudChip(String label, int inkColor, boolean accentFill) {
            TextView tv = a.text(label, 12f, accentFill ? Color.WHITE : inkColor);
            tv.setTypeface(null, Typeface.BOLD);
            tv.setSingleLine(true);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(a.dp(11), a.dp(6.5f), a.dp(11), a.dp(6.5f));
            if (accentFill) {
                tv.setBackground(MobileTheme.accentPillBg(a, 999));
            } else {
                GradientDrawable bg = a.bg(0x52141822, 999);
                bg.setStroke(MobileTheme.hairlinePx(a), 0x36FFFFFF);
                tv.setBackground(bg);
            }
            MobileMotion.bindPress(tv, 0.93f);
            return tv;
        }

        private void addHudChip(LinearLayout row, View chip) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = a.dp(7);
            row.addView(chip, lp);
        }

        private void setInteractiveWebMode(boolean enabled) {
            interactiveWebMode = enabled;
            if (webView != null) {
                try {
                    webView.getSettings().setBlockNetworkImage(!enabled);
                } catch (Throwable ignored) {
                }
            }
            if (enabled) {
                fadeOutBlackCurtain(blackCurtain);
                setHudVisible(false);
                interactiveExitPill.setVisibility(View.VISIBLE);
                a.toast("已开启网页触控，可直接点击网页内清晰度或播放控件");
            } else {
                interactiveExitPill.setVisibility(View.GONE);
                setHudVisible(true);
            }
            injectIsolationJs();
        }

        private void setHudVisible(boolean visible) {
            hudVisible = visible;
            a.ui.removeCallbacks(hideHudTask);
            if (topHudBar != null) {
                topHudBar.setVisibility(visible ? View.VISIBLE : View.GONE);
            }
            if (visible) {
                scheduleHudAutoHide();
            }
        }

        private void scheduleHudAutoHide() {
            a.ui.removeCallbacks(hideHudTask);
            a.ui.postDelayed(hideHudTask, 4200L);
        }

        @android.annotation.SuppressLint("AddJavascriptInterface")
        private void initOrAdoptWebView() {
            WebLiveHandoff adopted = consumePendingFullscreenHandoff(pageUrl);
            if (adopted != null && adopted.webView != null) {
                this.webView = adopted.webView;
                this.videoPlayingObserved = adopted.videoPlayingObserved;
                this.videoWidth = adopted.videoWidth;
                this.videoHeight = adopted.videoHeight;
                this.mutedObserved = adopted.muted;
                this.sniffedDirectStreamUrl = adopted.sniffedDirectStreamUrl;
                synchronized (sniffedDirectHeaders) {
                    sniffedDirectHeaders.clear();
                    sniffedDirectHeaders.putAll(adopted.sniffedDirectHeaders);
                }
                bindFullscreenWebViewClients(webView);
                reparentWebView(webView, webContainer);
                try {
                    webView.onResume();
                } catch (Throwable ignored) {
                }
                if (!sniffedDirectStreamUrl.isEmpty() && nativeUpgradePill != null) {
                    nativeUpgradePill.setVisibility(View.VISIBLE);
                }
                if (videoPlayingObserved) {
                    blackCurtain.setVisibility(View.GONE);
                    loadingPill.setVisibility(View.GONE);
                    if (mutedObserved && unmutePill != null) {
                        unmutePill.setVisibility(View.VISIBLE);
                    }
                } else {
                    snapBlackCurtainOpaque(blackCurtain);
                    loadingPill.setVisibility(View.VISIBLE);
                }
                injectEarlyHideJs();
                injectIsolationJs();
                a.ui.postDelayed(isolationHeartbeatTask, 450L);
                return;
            }

            WebView wv = null;
            try {
                wv = createConfiguredWebView(a, pageUrl, requestHeaders);
                bindFullscreenWebViewClients(wv);
            } catch (Throwable err) {
                AppLog.w("MobileWebLivePlayer", "WebView unavailable", err);
                if (wv != null) {
                    try {
                        wv.destroy();
                    } catch (Throwable ignored) {
                    }
                }
                a.toast("当前系统缺少 WebView 组件，无法打开网页直播源");
                navigateBackInstant();
                return;
            }

            this.webView = wv;
            webContainer.addView(wv, new FrameLayout.LayoutParams(-1, -1));
            snapBlackCurtainOpaque(blackCurtain);
            if (requestHeaders.isEmpty()) {
                wv.loadUrl(pageUrl);
            } else {
                wv.loadUrl(pageUrl, requestHeaders);
            }
            a.ui.postDelayed(isolationHeartbeatTask, 350L);
        }

        @android.annotation.SuppressLint("AddJavascriptInterface")
        private void bindFullscreenWebViewClients(WebView wv) {
            Cms.Config cfg = a.config;
            final List<String> adHosts = cfg != null ? cfg.ads : Collections.<String>emptyList();
            final List<Cms.SniffRule> sniffRules =
                    cfg != null ? cfg.rules : Collections.<Cms.SniffRule>emptyList();

            try {
                wv.removeJavascriptInterface("MarcoWebLive");
            } catch (Throwable ignored) {
            }
            wv.addJavascriptInterface(new JsBridge(), "MarcoWebLive");
            wv.setWebChromeClient(
                    new WebChromeClient() {
                        @Override
                        public void onProgressChanged(WebView view, int newProgress) {
                            if (closed) return;
                            if (!interactiveWebMode && newProgress >= 15 && newProgress <= 75) {
                                injectEarlyHideJs();
                            }
                            if (newProgress >= 55 && !videoPlayingObserved) {
                                injectIsolationJs();
                            }
                        }

                        @Override
                        public void onShowCustomView(View view, CustomViewCallback callback) {
                            if (closed) {
                                if (callback != null) callback.onCustomViewHidden();
                                return;
                            }
                            if (customFullscreenView != null && callback != null) {
                                callback.onCustomViewHidden();
                                return;
                            }
                            customFullscreenView = view;
                            customViewCallback = callback;
                            webContainer.addView(view, new FrameLayout.LayoutParams(-1, -1));
                            videoPlayingObserved = true;
                            fadeOutBlackCurtain(blackCurtain);
                            loadingPill.setVisibility(View.GONE);
                        }

                        @Override
                        public void onHideCustomView() {
                            if (customFullscreenView != null) {
                                webContainer.removeView(customFullscreenView);
                                customFullscreenView = null;
                            }
                            if (customViewCallback != null) {
                                try {
                                    customViewCallback.onCustomViewHidden();
                                } catch (Throwable ignored) {
                                }
                                customViewCallback = null;
                            }
                        }
                    });

            wv.setWebViewClient(
                    new WebViewClient() {
                        @Override
                        public WebResourceResponse shouldInterceptRequest(
                                WebView view, WebResourceRequest request) {
                            String u =
                                    request != null && request.getUrl() != null
                                            ? request.getUrl().toString()
                                            : "";
                            boolean mainFrame =
                                    Build.VERSION.SDK_INT >= 21
                                            && request != null
                                            && request.isForMainFrame();
                            if (!u.isEmpty()) {
                                if (!mainFrame
                                        && sniffedDirectStreamUrl.isEmpty()
                                        && !u.startsWith("blob:")
                                        && WebResolver.isMedia(u, pageUrl, sniffRules)) {
                                    onDirectStreamSniffed(u, request.getRequestHeaders());
                                    return null;
                                }
                                if (!interactiveWebMode
                                        && shouldBlockNonEssentialSubResource(
                                                u, pageUrl, mainFrame, adHosts)) {
                                    return new WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            new ByteArrayInputStream(new byte[0]));
                                }
                                if (interactiveWebMode && WebResolver.isBlockedAdUrl(u, adHosts)) {
                                    return new WebResourceResponse(
                                            "text/plain",
                                            "utf-8",
                                            new ByteArrayInputStream(new byte[0]));
                                }
                            }
                            return null;
                        }

                        @Override
                        public boolean shouldOverrideUrlLoading(
                                WebView view, WebResourceRequest request) {
                            String u =
                                    request != null && request.getUrl() != null
                                            ? request.getUrl().toString()
                                            : "";
                            return !Cms.isHttp(u);
                        }

                        @Override
                        public void onPageStarted(WebView view, String url, Bitmap favicon) {
                            if (closed) return;
                            if (!interactiveWebMode) {
                                if (!videoPlayingObserved) {
                                    snapBlackCurtainOpaque(blackCurtain);
                                }
                                injectEarlyHideJs();
                            }
                        }

                        @Override
                        public void onPageFinished(WebView view, String url) {
                            if (closed) return;
                            if (!interactiveWebMode) {
                                injectEarlyHideJs();
                            }
                            injectIsolationJs();
                        }

                        @Override
                        public boolean onRenderProcessGone(
                                WebView view, RenderProcessGoneDetail detail) {
                            if (!closed) {
                                a.ui.post(
                                        () -> {
                                            if (!closed) {
                                                a.toast("网页直播渲染进程已重置，正在自动恢复…");
                                                navigateBackInstant();
                                            }
                                        });
                            }
                            return true;
                        }
                    });
        }

        private void injectEarlyHideJs() {
            if (closed || webView == null || Build.VERSION.SDK_INT < 19) return;
            try {
                webView.evaluateJavascript(buildEarlyHideNonVideoDomJs(), null);
            } catch (Throwable ignored) {
            }
        }

        private void injectIsolationJs() {
            if (closed || webView == null || Build.VERSION.SDK_INT < 19) return;
            try {
                webView.evaluateJavascript(
                        buildCinemaVideoIsolationJs(userRequestedUnmute, interactiveWebMode), null);
            } catch (Throwable ignored) {
            }
        }

        private void onDirectStreamSniffed(String mediaUrl, Map<String, String> reqHeaders) {
            if (closed || mediaUrl == null || mediaUrl.isEmpty()) return;
            sniffedDirectStreamUrl = mediaUrl;
            synchronized (sniffedDirectHeaders) {
                sniffedDirectHeaders.clear();
                sniffedDirectHeaders.putAll(requestHeaders);
                if (reqHeaders != null) {
                    sniffedDirectHeaders.putAll(reqHeaders);
                }
                if (!sniffedDirectHeaders.containsKey("Referer")) {
                    sniffedDirectHeaders.put("Referer", pageUrl);
                }
            }
            a.ui.post(
                    () -> {
                        if (!closed && nativeUpgradePill != null) {
                            nativeUpgradePill.setVisibility(View.VISIBLE);
                        }
                    });
        }

        private void upgradeToNativePlayer() {
            String direct = sniffedDirectStreamUrl;
            if (direct == null || direct.isEmpty()) return;
            Map<String, String> hs = new LinkedHashMap<>();
            synchronized (sniffedDirectHeaders) {
                hs.putAll(sniffedDirectHeaders);
            }
            try {
                String cookie = CookieManager.getInstance().getCookie(direct);
                if ((cookie == null || cookie.isEmpty())) {
                    cookie = CookieManager.getInstance().getCookie(pageUrl);
                }
                if (cookie != null && !cookie.isEmpty() && !hs.containsKey("Cookie")) {
                    hs.put("Cookie", cookie);
                }
            } catch (Throwable ignored) {
            }
            if (activeSession == this) {
                activeSession = null;
            }
            teardownFast();
            Cms.Site liveSite = new Cms.Site();
            liveSite.key = "live";
            liveSite.name = source != null ? source.name : "直播";
            liveSite.api = direct;
            liveSite.type = 1;
            liveSite.headers.putAll(hs);
            Cms.Video v = new Cms.Video();
            v.title = channel.name;
            Cms.Episode ep = new Cms.Episode();
            ep.name = stream.label != null && !stream.label.isEmpty() ? stream.label : "网页直连";
            ep.url = direct;
            ep.headers.putAll(hs);
            try {
                ep.media.put("live", true);
            } catch (Exception ignored) {
            }
            LiveController.openLivePlayerScreen(a, liveSite, v, ep);
        }

        private void stepChannel(int delta) {
            if (a.liveSession == null
                    || a.liveSession.channels == null
                    || a.liveSession.channels.isEmpty()) {
                return;
            }
            int total = a.liveSession.channels.size();
            int nextIdx = ((a.liveSession.index + delta) % total + total) % total;
            a.liveSession.index = nextIdx;
            LiveCatalog.Channel nextCh = a.liveSession.channels.get(nextIdx);
            if (nextCh == null || nextCh.streams.isEmpty()) return;
            if (activeSession == this) activeSession = null;
            teardownFast();
            LiveController.playLive(a, a.liveSession.source, nextCh, nextCh.streams.get(0));
        }

        private void showLineSwitcher() {
            if (channel.streams == null || channel.streams.size() <= 1) return;
            String[] labels = LiveController.streamLabelsFor(a, channel);
            int curIdx = Math.max(0, channel.streams.indexOf(stream));
            MobileBottomSheet.showPicker(
                    a,
                    channel.name + " · 切换直播线路",
                    "支持官方网页稳定源与常规直播流无缝互切",
                    labels,
                    curIdx,
                    idx -> {
                        if (idx < 0 || idx >= channel.streams.size()) return;
                        LiveCatalog.Stream picked = channel.streams.get(idx);
                        if (picked == stream) return;
                        if (activeSession == this) activeSession = null;
                        teardownFast();
                        LiveController.playLive(
                                a,
                                source != null
                                        ? source
                                        : (a.liveSession != null
                                                ? a.liveSession.source
                                                : new LiveCatalog.Source()),
                                channel,
                                picked);
                    });
        }

        private boolean canHandBackToInlineLive() {
            if (closed || webView == null || customFullscreenView != null) return false;
            if (a.back.isEmpty()) return true;
            MainActivity.Screen prev = a.back.peek();
            return prev != null
                    && prev.home
                    && MobileRootShell.activeTab == MobileRootShell.TAB_LIVE;
        }

        void navigateBackInstant() {
            if (activeSession == this) {
                activeSession = null;
            }
            if (canHandBackToInlineLive()) {
                closed = true;
                a.ui.removeCallbacks(hideHudTask);
                a.ui.removeCallbacks(isolationHeartbeatTask);
                if (a.getWindow() != null && !MobileFloatingMiniPlayer.isPlaying(a)) {
                    a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
                WebView warm = webView;
                webView = null;
                try {
                    if (warm.getParent() instanceof ViewGroup) {
                        ((ViewGroup) warm.getParent()).removeView(warm);
                    }
                    warm.getSettings().setBlockNetworkImage(true);
                } catch (Throwable ignored) {
                }
                Map<String, String> sniffCopy = new LinkedHashMap<>();
                synchronized (sniffedDirectHeaders) {
                    sniffCopy.putAll(sniffedDirectHeaders);
                }
                setPendingReturnHandoff(
                        new WebLiveHandoff(
                                warm,
                                source,
                                channel,
                                stream,
                                pageUrl,
                                requestHeaders,
                                videoPlayingObserved,
                                videoWidth,
                                videoHeight,
                                mutedObserved,
                                sniffedDirectStreamUrl,
                                sniffCopy));
            } else {
                teardownFast();
            }
            a.applyMobileSystemBars(false);
            boolean restorePortrait = a.shouldLockPortraitOnPlayerExit();
            a.setRequestedOrientation(
                    restorePortrait
                            ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            : ActivityInfo.SCREEN_ORIENTATION_USER);
            if (restorePortrait && a.usableWidth > a.usableHeight && a.usableHeight > 0) {
                int tmp = a.usableWidth;
                a.usableWidth = a.usableHeight;
                a.usableHeight = tmp;
            }
            if (a.windowTracker != null) {
                a.ui.post(
                        () -> {
                            if (!a.isFinishing() && a.windowTracker != null) {
                                a.windowTracker.refreshNow();
                            }
                        });
            }
            if (restorePortrait) {
                a.ui.postDelayed(
                        () -> {
                            if (!a.isFinishing() && (a.current == null || !a.current.player)) {
                                a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER);
                            }
                        },
                        420L);
            }
            if (!a.back.isEmpty()) {
                a.generation++;
                a.current = a.back.pop();
                a.renderReturn(a.current);
                a.restore(a.current);
            } else {
                MobileRootShell.openTab(a, MobileRootShell.TAB_LIVE);
            }
        }

        /**
         * Sub-millisecond synchronous detach + deferred WebView destruction so clicking top-left
         * Back responds on the immediate next frame (&lt; 3ms) with zero WebView memory residue.
         */
        void teardownFast() {
            if (closed) return;
            closed = true;
            a.ui.removeCallbacks(hideHudTask);
            a.ui.removeCallbacks(isolationHeartbeatTask);
            if (a.getWindow() != null && !MobileFloatingMiniPlayer.isPlaying(a)) {
                a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            final WebView doomed = webView;
            webView = null;
            if (customFullscreenView != null && webContainer != null) {
                try {
                    webContainer.removeView(customFullscreenView);
                } catch (Throwable ignored) {
                }
                customFullscreenView = null;
            }
            destroyWebViewFast(a, doomed);
        }

        private final class JsBridge {
            @JavascriptInterface
            public void onVideoPlaying(final int w, final int h, final boolean muted) {
                a.ui.post(
                        () -> {
                            if (closed) return;
                            videoPlayingObserved = true;
                            videoWidth = w;
                            videoHeight = h;
                            mutedObserved = muted;
                            fadeOutBlackCurtain(blackCurtain);
                            if (loadingPill != null
                                    && loadingPill.getVisibility() == View.VISIBLE) {
                                loadingPill.setVisibility(View.GONE);
                            }
                            if (unmutePill != null) {
                                unmutePill.setVisibility(muted ? View.VISIBLE : View.GONE);
                            }
                        });
            }

            @JavascriptInterface
            public void onMutedAutoplay() {
                a.ui.post(
                        () -> {
                            if (!closed && unmutePill != null) {
                                mutedObserved = true;
                                unmutePill.setVisibility(View.VISIBLE);
                            }
                        });
            }

            @JavascriptInterface
            public void onVideoBuffering() {
                a.ui.post(
                        () -> {
                            if (!closed && loadingPill != null && !videoPlayingObserved) {
                                loadingText.setText("正在缓冲网页直播流…");
                                loadingPill.setVisibility(View.VISIBLE);
                            }
                        });
            }
        }
    }
}
