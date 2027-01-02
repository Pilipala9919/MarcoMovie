package com.pilipala.marcomovie;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Window;
import android.view.WindowManager;

/**
 * Day/Night semantic design-token engine and API-graded frost helpers for Android Mobile / Tablet.
 *
 * <p>Core state resolution ({@link #isDarkForConfig(int, int)}, {@link #forState(boolean, int)},
 * {@link #withAlpha(int, int)}, {@link #themeModeLabel(int)}) is pure Java with zero Android
 * runtime calls so JVM unit tests can verify all theme modes and accent presets directly.
 */
final class MobileTheme {
    static final int MODE_SYSTEM = 0;
    static final int MODE_LIGHT = 1;
    static final int MODE_DARK = 2;

    static final int ACCENT_COUNT = 6;

    static final String[] ACCENT_NAMES = {
        "经典蔚蓝", "绯红玫粉", "翡翠青绿", "鸢尾霓紫", "琥珀流金", "石墨雅灰", "珊瑚暖橙", "碧水青黛"
    };

    static final int[] ACCENT_COLORS = {
        0xFF007AFF,
        0xFFFF2D55,
        0xFF10B981,
        0xFF8B5CF6,
        0xFFF59E0B,
        0xFF64748B,
        0xFFF97316,
        0xFF14B8A6
    };

    private static final int UI_MODE_NIGHT_MASK_CONST = 0x30;
    private static final int UI_MODE_NIGHT_YES_CONST = 0x20;

    private MobileTheme() {}

    /** Semantic Day (Daylight Alabaster) & Night (Cinema Obsidian) token palette. */
    static final class Palette {
        final boolean isDark;
        final int bgCanvas;
        final int bgCard;
        final int bgSheet;
        final int bgSubtle;
        final int bgPressed;
        final int textPrimary;
        final int textSecondary;
        final int textTertiary;
        final int hairline;
        final int dockSurface;
        final int dockSurfaceOpaque;
        final int dockStroke;
        final int pillSelectedFill;
        final int pillUnselectedFill;
        final int scrimBackdrop;
        final int handleColor;
        final int accent;
        final int accentSoft;
        final int accentOnFill;
        final int danger;
        final int success;
        final int warning;

        Palette(boolean dark, int accentColor) {
            this.isDark = dark;
            this.accent = accentColor;
            this.accentOnFill = computeAccentOnFill(accentColor);
            this.danger = 0xFFFF3B30;
            this.success = 0xFF10B981;
            this.warning = 0xFFF59E0B;
            if (dark) {
                this.bgCanvas = 0xFF0A0B0E;
                this.bgCard = 0xFF15171E;
                this.bgSheet = 0xFF161922;
                this.bgSubtle = 0xFF20232D;
                this.bgPressed = 0xFF282C38;
                this.textPrimary = 0xFFF3F5F9;
                this.textSecondary = 0xFF949BA8;
                this.textTertiary = 0xFF606775;
                this.hairline = 0x14FFFFFF;
                this.dockSurface = 0xF0151822;
                this.dockSurfaceOpaque = 0xFA151821;
                this.dockStroke = 0x29FFFFFF;
                this.pillSelectedFill = withAlpha(accentColor, 0x33);
                this.pillUnselectedFill = 0xFF20232D;
                this.scrimBackdrop = 0x8A000000;
                this.handleColor = 0x3DFFFFFF;
                this.accentSoft = withAlpha(accentColor, 0x2E);
            } else {
                this.bgCanvas = 0xFFF3F5F9;
                this.bgCard = 0xFFFFFFFF;
                this.bgSheet = 0xFFFFFFFF;
                this.bgSubtle = 0xFFE7EBF2;
                this.bgPressed = 0xFFDFE5EE;
                this.textPrimary = 0xFF11141A;
                this.textSecondary = 0xFF5C6472;
                this.textTertiary = 0xFF8E96A5;
                this.hairline = 0x12000000;
                this.dockSurface = 0xF5FFFFFF;
                this.dockSurfaceOpaque = 0xFCFFFFFF;
                this.dockStroke = 0x1A000000;
                this.pillSelectedFill = withAlpha(accentColor, 0x1F);
                this.pillUnselectedFill = 0xFFE7EBF2;
                this.scrimBackdrop = 0x66000000;
                this.handleColor = 0x2E11141A;
                this.accentSoft = withAlpha(accentColor, 0x1E);
            }
        }
    }

    /** Pure-JVM theme polarity resolver for {@link Configuration#uiMode} and {@link Prefs#THEME_MODE}. */
    static boolean isDarkForConfig(int uiMode, int mode) {
        if (mode == MODE_LIGHT) return false;
        if (mode == MODE_DARK) return true;
        return (uiMode & UI_MODE_NIGHT_MASK_CONST) == UI_MODE_NIGHT_YES_CONST;
    }

    static boolean isDark(Context ctx, int mode) {
        if (mode == MODE_LIGHT) return false;
        if (mode == MODE_DARK) return true;
        if (ctx == null || ctx.getResources() == null) return true;
        Configuration cfg = ctx.getResources().getConfiguration();
        if (cfg == null) return true;
        return isDarkForConfig(cfg.uiMode, mode);
    }

    static boolean isDark(MainActivity a) {
        if (a == null) return true;
        int mode = themeMode(a);
        return isDark(a, mode);
    }

    static int themeMode(MainActivity a) {
        if (a == null) return MODE_SYSTEM;
        int raw = a.mobilePrefs().getInt(Prefs.THEME_MODE, MODE_SYSTEM);
        return raw >= MODE_SYSTEM && raw <= MODE_DARK ? raw : MODE_SYSTEM;
    }

    /** Pure-JVM palette factory for unit tests and runtime lookups. */
    static Palette forState(boolean dark, int accentPreset) {
        return new Palette(dark, Prefs.accentColorForPreset(accentPreset));
    }

    static Palette of(MainActivity a) {
        if (a == null) return forState(true, 0);
        int preset = a.mobilePrefs().getInt(Prefs.ACCENT_PRESET, 0);
        return forState(isDark(a), preset);
    }

    static int withAlpha(int color, int alpha) {
        int clamped = Math.max(0, Math.min(255, alpha));
        return (color & 0x00FFFFFF) | (clamped << 24);
    }

    /**
     * Pure-JVM RGB tonal surface mixer for Android 16 Material 3 Expressive containers: blends
     * {@code tint} into {@code base} by {@code ratio ∈ [0, 1]} while preserving {@code base}'s
     * alpha channel.
     */
    static int blend(int base, int tint, float ratio) {
        float t = Math.max(0f, Math.min(1f, ratio));
        int a = (base >>> 24) & 0xFF;
        int br = (base >> 16) & 0xFF;
        int bg = (base >> 8) & 0xFF;
        int bb = base & 0xFF;
        int tr = (tint >> 16) & 0xFF;
        int tg = (tint >> 8) & 0xFF;
        int tb = tint & 0xFF;
        int r = Math.round(br + (tr - br) * t);
        int g = Math.round(bg + (tg - bg) * t);
        int b = Math.round(bb + (tb - bb) * t);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    static int computeAccentOnFill(int accentColor) {
        int r = (accentColor >> 16) & 0xFF;
        int g = (accentColor >> 8) & 0xFF;
        int b = accentColor & 0xFF;
        float luma = 0.299f * r + 0.587f * g + 0.114f * b;
        return luma >= 165f ? 0xFF11141A : 0xFFFFFFFF;
    }

    static String themeModeLabel(int mode) {
        switch (mode) {
            case MODE_LIGHT:
                return "浅色日间";
            case MODE_DARK:
                return "深色夜间";
            case MODE_SYSTEM:
            default:
                return "跟随系统";
        }
    }

    static String accentName(int preset) {
        if (preset >= 0 && preset < ACCENT_NAMES.length) {
            return ACCENT_NAMES[preset];
        }
        return ACCENT_NAMES[0];
    }

    /**
     * Pure-JVM concentric inner radius resolver ({@code R_inner = max(minInner, R_outer - pad)})
     * enforcing optical nested curvature harmony across sheets, modals, and grouped cards.
     */
    static float computeConcentricInnerRadiusDp(
            float outerRadiusDp, float paddingDp, float minInnerRadiusDp) {
        float floor =
                (Float.isNaN(minInnerRadiusDp) || Float.isInfinite(minInnerRadiusDp))
                        ? 0f
                        : Math.max(0f, minInnerRadiusDp);
        if (Float.isNaN(outerRadiusDp)
                || Float.isInfinite(outerRadiusDp)
                || Float.isNaN(paddingDp)
                || Float.isInfinite(paddingDp)) {
            return floor;
        }
        return Math.max(floor, outerRadiusDp - Math.max(0f, paddingDp));
    }

    /** Borderless card surface using semantic {@code bgCard} (zero stroke). */
    static GradientDrawable cardBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(p.bgCard);
        d.setCornerRadius(a.dp(radiusDp));
        return d;
    }

    /** Borderless subtle surface using semantic {@code bgSubtle} (zero stroke). */
    static GradientDrawable subtleBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(p.bgSubtle);
        d.setCornerRadius(a.dp(radiusDp));
        return d;
    }

    /** Rounded surface with explicit fill and hairline stroke color. */
    static GradientDrawable outlinedBg(
            MainActivity a, int fillColor, int strokeColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(a.dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(hairlinePx(a), strokeColor);
        }
        return d;
    }

    /** Borderless pressed-state fill using semantic {@code bgPressed}. */
    static GradientDrawable pressedBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(p.bgPressed);
        d.setCornerRadius(a.dp(radiusDp));
        return d;
    }

    /**
     * Sculpted grouped-section card surface ({@code 18dp} default) with whisper-fine specular
     * structure rim so grouped settings and forms stand cleanly off {@code bgCanvas} in both Day
     * and Night modes.
     */
    static GradientDrawable groupedCardBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d;
        if (a.isReducedTransparency()) {
            d = new GradientDrawable();
            d.setColor(p.bgCard);
        } else if (p.isDark) {
            int top = blend(p.bgCard, 0xFFFFFFFF, 0.025f);
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM, new int[] {top, p.bgCard});
        } else {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xFFFFFFFF, 0xFFFCFDFF});
        }
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(hairlinePx(a), p.isDark ? 0x18FFFFFF : 0x100F172A);
        return d;
    }

    /**
     * Softly tinted icon medallion surface with a subtle matching inner ring stroke for settings
     * and sheet action rows.
     */
    static GradientDrawable iconMedallionBg(MainActivity a, int tintColor, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(withAlpha(tintColor, p.isDark ? 0x26 : 0x1A));
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(hairlinePx(a), withAlpha(tintColor, p.isDark ? 0x4C : 0x30));
        return d;
    }

    /**
     * Sculpted top-lit glass-ceramic bottom sheet surface supporting asymmetric top/bottom corner
     * radii and directional specular rim catchlight.
     */
    static GradientDrawable sheetSurfaceBg(
            MainActivity a, float topRadiusDp, float bottomRadiusDp, boolean forceDarkCinema) {
        Palette p = of(a);
        boolean dark = forceDarkCinema || p.isDark;
        boolean reduced = a.isReducedTransparency();
        GradientDrawable d;
        if (reduced) {
            d = new GradientDrawable();
            d.setColor(forceDarkCinema ? 0xF5141720 : p.bgSheet);
        } else if (forceDarkCinema) {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xEB1D2230, 0xF0151822, 0xF511141C});
        } else if (dark) {
            int top = blend(0xFF1E222E, p.accent, 0.025f);
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {top, p.bgSheet, 0xFF12151D});
        } else {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xFFFFFFFF, 0xFFFCFDFF, 0xFFF5F8FC});
        }
        float rt = a.dp(topRadiusDp);
        float rb = a.dp(bottomRadiusDp);
        if (Math.abs(rt - rb) < 0.5f) {
            d.setCornerRadius(rt);
        } else {
            d.setCornerRadii(new float[] {rt, rt, rt, rt, rb, rb, rb, rb});
        }
        d.setStroke(Math.max(1, Math.round(a.dp(0.75f))), dark ? 0x26FFFFFF : 0x160F172A);
        return d;
    }

    /** Sculpted dark-cinema right-hand side drawer surface for landscape player sheets. */
    static GradientDrawable sideSheetSurfaceBg(MainActivity a, float leftRadiusDp) {
        boolean reduced = a.isReducedTransparency();
        GradientDrawable d;
        if (reduced) {
            d = new GradientDrawable();
            d.setColor(0xF5141720);
        } else {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xEB1D2230, 0xF2141720, 0xF610131B});
        }
        float r = a.dp(leftRadiusDp);
        d.setCornerRadii(new float[] {r, r, 0f, 0f, 0f, 0f, r, r});
        d.setStroke(Math.max(1, Math.round(a.dp(0.75f))), 0x28FFFFFF);
        return d;
    }

    /** Symmetric 4-corner sculpted top-lit modal card surface for {@link AppDialog} & alerts. */
    static GradientDrawable modalSurfaceBg(MainActivity a, float radiusDp) {
        return sheetSurfaceBg(a, radiusDp, radiusDp, false);
    }

    /** Frosted circular medallion for sheet Close and Back controls. */
    static GradientDrawable circularChromeButtonBg(MainActivity a, boolean forceDarkCinema) {
        Palette p = of(a);
        boolean dark = forceDarkCinema || p.isDark;
        GradientDrawable d =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        dark
                                ? new int[] {0x2EFFFFFF, 0x1AFFFFFF}
                                : new int[] {0xFFF1F4F9, 0xFFE4E9F2});
        d.setCornerRadius(a.dp(999f));
        d.setStroke(hairlinePx(a), dark ? 0x28FFFFFF : 0x180F172A);
        return d;
    }

    /**
     * Tonal capsule / choice-row surface combining soft chromatic fill AND crisp hairline border in
     * active state (never relying on fill color alone).
     */
    static GradientDrawable tonalPillBg(MainActivity a, boolean active, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d;
        if (active) {
            d = new GradientDrawable();
            d.setColor(p.pillSelectedFill);
            d.setCornerRadius(a.dp(radiusDp));
            d.setStroke(
                    Math.max(1, Math.round(a.dp(0.8f))),
                    withAlpha(p.accent, p.isDark ? 0x6E : 0x4E));
            return d;
        }
        if (a.isReducedTransparency()) {
            d = new GradientDrawable();
            d.setColor(p.bgSubtle);
        } else if (p.isDark) {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xFF242834, 0xFF1D202A});
        } else {
            d =
                    new GradientDrawable(
                            GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[] {0xFFEDF1F7, 0xFFE5EAF2});
        }
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(hairlinePx(a), p.isDark ? 0x18FFFFFF : 0x120F172A);
        return d;
    }

    /** Soft accent capsule with luminous matching border for sheet header actions and banners. */
    static GradientDrawable softAccentPillBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(p.accentSoft);
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(
                Math.max(1, Math.round(a.dp(0.75f))), withAlpha(p.accent, p.isDark ? 0x5E : 0x42));
        return d;
    }

    static Drawable pillBg(MainActivity a, boolean selected, float radiusDp) {
        Palette p = of(a);
        // Repeated filters use a quiet fill. Reserve the dock's depth for primary actions.
        return selected ? tonalPillBg(a, true, radiusDp) : a.bg(p.bgSubtle, radiusDp);
    }

    /** Full-width actions share the same concentric corner radius as confirmation modals. */
    static Drawable primaryActionBg(MainActivity a) {
        return accentPillBg(a, 16);
    }

    /** Sculpted top-lit destructive CTA matching {@link #primaryActionBg(MainActivity)} bevel. */
    static Drawable dangerActionBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        return new SculptedActionDrawable(p.isDark, true, p.danger, hairlinePx(a), a.dp(radiusDp));
    }

    static Drawable accentPillBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        return new SculptedActionDrawable(p.isDark, true, p.accent, hairlinePx(a), a.dp(radiusDp));
    }

    static Drawable insetControl(MainActivity a, Drawable fill, float xDp, float yDp) {
        int x = a.dp(xDp), y = a.dp(yDp);
        return new android.graphics.drawable.InsetDrawable(fill, x, y, x, y);
    }

    static Drawable controlTray(MainActivity a, float radiusDp) {
        Palette p = of(a);
        return a.bg(p.isDark ? 0xFF26282F : 0xFFE6E9EF, radiusDp);
    }

    static Drawable selectedSegment(MainActivity a) {
        Palette p = of(a);
        return outlinedBg(
                a, p.isDark ? 0xFF484A52 : Color.WHITE, p.isDark ? 0x14FFFFFF : 0x080F172A, 9);
    }

    /**
     * Unified Optical Frosted Chrome surface shared across EVERY floating control in Android Mobile:
     * bottom Dynamic Pill, persistent top-right action capsules across Home / Live / Library, and
     * Detail screen floating controls — guaranteeing 100% material parity with zero fragmentation.
     */
    static GradientDrawable unifiedChromeBg(MainActivity a, boolean overDarkHero, float radiusDp) {
        Palette p = of(a);
        boolean reduced = a.isReducedTransparency();
        int topFill;
        int bottomFill;
        int rimColor;
        if (overDarkHero) {
            if (reduced) {
                topFill = 0xF0151821;
                bottomFill = 0xF511131B;
            } else {
                topFill = 0xB8181B24;
                bottomFill = 0xCC11131B;
            }
            rimColor = 0x30FFFFFF;
        } else if (reduced) {
            topFill = p.dockSurfaceOpaque;
            bottomFill = p.dockSurfaceOpaque;
            rimColor = p.isDark ? 0x29FFFFFF : 0x200F172A;
        } else if (p.isDark) {
            topFill = blend(0xE81C1F29, p.accent, 0.03f);
            bottomFill = blend(0xF212151C, p.accent, 0.02f);
            rimColor = 0x2BFFFFFF;
        } else {
            topFill = 0xF5FFFFFF;
            bottomFill = 0xEEF3F5F9;
            rimColor = 0x1E0F172A;
        }
        GradientDrawable d =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM, new int[] {topFill, bottomFill});
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(Math.max(1, Math.round(a.dp(0.75f))), rimColor);
        return d;
    }

    /** Primary icon/text ink over {@link #unifiedChromeBg(MainActivity, boolean, float)}. */
    static int unifiedChromeInk(Palette p, boolean overDarkHero) {
        if (overDarkHero) return 0xF5FFFFFF;
        return p.textPrimary;
    }

    /** Hairline divider inside a fused {@link #unifiedChromeBg(MainActivity, boolean, float)} capsule. */
    static int unifiedChromeDivider(Palette p, boolean overDarkHero) {
        if (overDarkHero) return 0x2BFFFFFF;
        return p.isDark ? 0x24FFFFFF : 0x1A0F172A;
    }

    /** Persistent top bar backdrop: soft scrim over Hero, seamless transparent at rest, feathered gradient while scrolling. */
    static GradientDrawable unifiedTopBarBackdropBg(MainActivity a, boolean overDarkHero) {
        return unifiedTopBarBackdropBg(a, overDarkHero, true);
    }

    static GradientDrawable unifiedTopBarBackdropBg(
            MainActivity a, boolean overDarkHero, boolean scrolled) {
        Palette p = of(a);
        if (overDarkHero) {
            return new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[] {0xA8080A0F, 0x42080A0F, 0x00080A0F});
        }
        if (!scrolled) {
            return null;
        }
        int top = withAlpha(p.bgCanvas, p.isDark ? 0xF5 : 0xFA);
        int mid = withAlpha(p.bgCanvas, p.isDark ? 0xE6 : 0xF0);
        int fade = withAlpha(p.bgCanvas, 0x00);
        return new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[] {top, mid, fade});
    }

    /**
     * Compact bottom-edge feathered gradient veil shown strictly beneath the frameless collapsed
     * Home Brand wordmark, matching {@link #unifiedTopBarBackdropBg}'s optical mist DNA without
     * encroaching onto poster content above.
     */
    static GradientDrawable unifiedBottomCollapsedMistBg(MainActivity a) {
        Palette p = of(a);
        int b0 = withAlpha(p.bgCanvas, p.isDark ? 0xF0 : 0xF6);
        int b1 = withAlpha(p.bgCanvas, p.isDark ? 0xCC : 0xD8);
        int b2 = withAlpha(p.bgCanvas, p.isDark ? 0x76 : 0x86);
        int b3 = withAlpha(p.bgCanvas, p.isDark ? 0x24 : 0x2C);
        int b4 = withAlpha(p.bgCanvas, 0x00);
        return new GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP, new int[] {b0, b1, b2, b3, b4});
    }

    /**
     * Refined floating Dock / Dynamic Pill surface delegating to {@link #unifiedChromeBg} so bottom
     * chrome and top-right actions share identical optical shading and rim strokes.
     */
    static GradientDrawable dockFrostBg(MainActivity a, float radiusDp) {
        return unifiedChromeBg(a, false, radiusDp);
    }

    /**
     * Unified Ceramic (陶瓷) control surface matching {@link MobileDynamicPill}'s satin porcelain
     * (Light) and brushed obsidian (Dark) tactile finish: soft 3-stop gradient + top catchlight
     * sheen + top-lit bevel rim + real HWUI rounded elevation shadow.
     */
    static Drawable ceramicControlBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        return new CeramicChromeDrawable(p.isDark, false, a.dp(radiusDp), Math.max(1f, a.dp(1.0f)));
    }

    static Drawable ceramicChipBg(MainActivity a, boolean selected, float radiusDp) {
        return pillBg(a, selected, radiusDp);
    }

    /**
     * HarmonyOS {@code _OhosDetailGlassButton} smoked translucent cinema glass for Detail top
     * floating actions — maintains uniform dark smoked glass over hero artwork in both Day and
     * Night themes, with a rose-tinted active state for favorited hearts.
     */
    static GradientDrawable ohosDetailTopGlassBg(
            MainActivity a, float radiusDp, boolean activeRose) {
        int topFill = activeRose ? 0x524A1828 : 0x361B1F2B;
        int botFill = activeRose ? 0x6632101C : 0x45121620;
        int rim = activeRose ? 0x6EFF6B86 : 0x33FFFFFF;
        GradientDrawable d =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM, new int[] {topFill, botFill});
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(Math.max(1, Math.round(a.dp(0.75f))), rim);
        return d;
    }

    /**
     * HarmonyOS {@code _ohosRouteDeck} unified card surface ({@code 20-22dp} radius, subtle smoked
     * translucent card in Dark Mode and crisp elevated satin card in Light Mode).
     */
    static GradientDrawable ohosDetailCardBg(MainActivity a, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        d.setColor(p.isDark ? 0xFF171A24 : 0xFFFFFFFF);
        d.setCornerRadius(a.dp(radiusDp));
        d.setStroke(Math.max(1, Math.round(a.dp(0.75f))), p.isDark ? 0x29FFFFFF : 0x180F172A);
        return d;
    }

    /**
     * Unified capsule chip surface for Detail episode toolbar actions, line chips, and badges so
     * every button on the Detail page shares one cohesive visual language.
     */
    static GradientDrawable ohosDetailChipBg(MainActivity a, boolean active, float radiusDp) {
        Palette p = of(a);
        GradientDrawable d = new GradientDrawable();
        if (active) {
            d.setColor(withAlpha(p.accent, p.isDark ? 0x36 : 0x1F));
            d.setStroke(
                    Math.max(1, Math.round(a.dp(0.85f))),
                    withAlpha(p.accent, p.isDark ? 0x88 : 0x66));
        } else {
            d.setColor(p.isDark ? 0x1AFFFFFF : 0xFFEDF1F7);
            d.setStroke(Math.max(1, Math.round(a.dp(0.7f))), p.isDark ? 0x24FFFFFF : 0x160F172A);
        }
        d.setCornerRadius(a.dp(radiusDp));
        return d;
    }

    /** HarmonyOS Detail primary stadium Play CTA background. */
    static GradientDrawable ohosDetailPrimaryPlayBg(MainActivity a) {
        Palette p = of(a);
        int top = blend(p.accent, 0xFFFFFFFF, p.isDark ? 0.14f : 0.08f);
        int bot = blend(p.accent, 0xFF000000, p.isDark ? 0.10f : 0.06f);
        GradientDrawable d =
                new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[] {top, bot});
        d.setCornerRadius(a.dp(999f));
        d.setStroke(Math.max(1, Math.round(a.dp(0.8f))), 0x3DFFFFFF);
        return d;
    }

    /**
     * Sculpted frosted-glass outer capsule shell with directional top catchlight and crisp HWUI
     * rounded shadow outline — cool silver-pearl frosted tray in Light Mode so luminous ceramic
     * cards pop crisply, and smoked obsidian glass in Dark Mode.
     */
    static final class CapsuleShellDrawable extends Drawable {
        private final boolean isDark;
        private final float radiusPx;
        private final float strokePx;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint innerHighlightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF insetRect = new RectF();

        CapsuleShellDrawable(boolean isDark, float radiusPx, float strokePx) {
            this.isDark = isDark;
            this.radiusPx = radiusPx;
            this.strokePx = Math.max(1f, strokePx);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(this.strokePx);
            innerHighlightPaint.setStyle(Paint.Style.STROKE);
            innerHighlightPaint.setStrokeWidth(this.strokePx);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            super.onBoundsChange(b);
            if (b.width() <= 0 || b.height() <= 0) return;
            rect.set(b.left, b.top, b.right, b.bottom);
            float half = strokePx * 0.5f;
            insetRect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            fillPaint.setShader(
                    new LinearGradient(
                            0f,
                            b.top,
                            0f,
                            b.bottom,
                            isDark ? 0xF2171B26 : 0xF4EAEFF7,
                            isDark ? 0xF80A0D15 : 0xF6D8E0EE,
                            Shader.TileMode.CLAMP));
            rimPaint.setShader(
                    new LinearGradient(
                            0f,
                            b.top,
                            0f,
                            b.bottom,
                            isDark ? 0x42FFFFFF : 0xF4FFFFFF,
                            isDark ? 0x16FFFFFF : 0x260F172A,
                            Shader.TileMode.CLAMP));
            innerHighlightPaint.setShader(
                    new LinearGradient(
                            0f,
                            b.top,
                            0f,
                            b.top + b.height() * 0.45f,
                            isDark ? 0x1EFFFFFF : 0x80FFFFFF,
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.isEmpty()) return;
            float r = Math.min(radiusPx, Math.min(rect.width(), rect.height()) * 0.5f);
            canvas.drawRoundRect(rect, r, r, fillPaint);
            canvas.drawRoundRect(insetRect, r, r, rimPaint);
            canvas.save();
            canvas.clipRect(rect.left, rect.top, rect.right, rect.top + rect.height() * 0.45f);
            float inset2 = strokePx * 1.5f;
            canvas.drawRoundRect(
                    rect.left + inset2,
                    rect.top + inset2,
                    rect.right - inset2,
                    rect.bottom - inset2,
                    Math.max(1f, r - inset2),
                    Math.max(1f, r - inset2),
                    innerHighlightPaint);
            canvas.restore();
        }

        @Override
        public void getOutline(Outline outline) {
            if (Build.VERSION.SDK_INT >= 21) {
                Rect b = getBounds();
                if (!b.isEmpty()) {
                    float r = Math.min(radiusPx, Math.min(b.width(), b.height()) * 0.5f);
                    outline.setRoundRect(b, r);
                }
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
            innerHighlightPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            fillPaint.setColorFilter(cf);
            rimPaint.setColorFilter(cf);
            innerHighlightPaint.setColorFilter(cf);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Shared dock and page controls. Shaders are rebuilt only when the view bounds change. */
    static final class SculptedActionDrawable extends Drawable {
        private final boolean isDark;
        private final boolean active;
        private final float radiusPx;
        private final int accentColor;
        private final float strokePx;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF insetRect = new RectF();

        SculptedActionDrawable(boolean isDark, boolean active, int accentColor, float strokePx) {
            this(isDark, active, accentColor, strokePx, Float.MAX_VALUE);
        }

        SculptedActionDrawable(
                boolean isDark, boolean active, int accentColor, float strokePx, float radiusPx) {
            this.isDark = isDark;
            this.radiusPx = radiusPx;
            this.active = active;
            this.accentColor = accentColor;
            this.strokePx = Math.max(1f, strokePx);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(this.strokePx);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            super.onBoundsChange(b);
            if (b.width() <= 0 || b.height() <= 0) return;
            rect.set(b.left, b.top, b.right, b.bottom);
            float half = strokePx * 0.5f;
            insetRect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            if (active) {
                int topTint = blendWhite(accentColor, 0.22f);
                fillPaint.setShader(
                        new LinearGradient(
                                0f,
                                b.top,
                                0f,
                                b.bottom,
                                topTint,
                                accentColor,
                                Shader.TileMode.CLAMP));
                rimPaint.setShader(
                        new LinearGradient(
                                0f,
                                b.top,
                                0f,
                                b.bottom,
                                0x70FFFFFF,
                                0x18FFFFFF,
                                Shader.TileMode.CLAMP));
            } else {
                int top = isDark ? 0x2EFFFFFF : 0xFAFFFFFF;
                int bottom = isDark ? 0x12FFFFFF : 0xE6E4EAF4;
                fillPaint.setShader(
                        new LinearGradient(
                                0f, b.top, 0f, b.bottom, top, bottom, Shader.TileMode.CLAMP));
                rimPaint.setShader(
                        new LinearGradient(
                                0f,
                                b.top,
                                0f,
                                b.bottom,
                                isDark ? 0x46FFFFFF : 0xFFFFFFFF,
                                isDark ? 0x14FFFFFF : 0x240F172A,
                                Shader.TileMode.CLAMP));
            }
        }

        private static int blendWhite(int color, float ratio) {
            int r = (int) (Color.red(color) + (255 - Color.red(color)) * ratio);
            int g = (int) (Color.green(color) + (255 - Color.green(color)) * ratio);
            int bl = (int) (Color.blue(color) + (255 - Color.blue(color)) * ratio);
            return Color.argb(255, Math.min(255, r), Math.min(255, g), Math.min(255, bl));
        }

        private boolean pressed;
        private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        @Override
        public boolean isStateful() {
            return true;
        }

        @Override
        protected boolean onStateChange(int[] states) {
            boolean down = false;
            for (int state : states) if (state == android.R.attr.state_pressed) down = true;
            if (pressed == down) return false;
            pressed = down;
            invalidateSelf();
            return true;
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.isEmpty()) return;
            float r = Math.min(radiusPx, Math.min(rect.width(), rect.height()) * 0.5f);
            canvas.drawRoundRect(rect, r, r, fillPaint);
            if (pressed) {
                pressPaint.setColor(isDark ? 0x1FFFFFFF : 0x160A1426);
                canvas.drawRoundRect(rect, r, r, pressPaint);
            }
            canvas.drawRoundRect(insetRect, r, r, rimPaint);
        }

        @Override
        public void getOutline(Outline outline) {
            if (Build.VERSION.SDK_INT >= 21) {
                Rect b = getBounds();
                if (!b.isEmpty()) {
                    outline.setRoundRect(
                            b, Math.min(radiusPx, Math.min(b.width(), b.height()) * 0.5f));
                    outline.setAlpha(isDark ? 0.22f : 0.30f);
                }
            }
        }

        @Override
        public void setAlpha(int alpha) {
            fillPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            fillPaint.setColorFilter(cf);
            rimPaint.setColorFilter(cf);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Primary icon/text ink on {@link #ceramicControlBg(MainActivity, float)}. */
    static int ceramicControlInk(Palette p) {
        return (p != null && p.isDark) ? 0xFFF5F7FA : 0xFF111827;
    }

    /** Secondary chevron/subtitle ink on {@link #ceramicControlBg(MainActivity, float)}. */
    static int ceramicControlSubInk(Palette p) {
        return (p != null && p.isDark) ? 0xFFB8C0D0 : 0xFF4B5563;
    }

    /** Real HWUI shadow elevation (dp) for floating Ceramic controls. */
    static float ceramicControlElevationDp(Palette p) {
        return (p != null && p.isDark) ? 6f : 4.5f;
    }

    /** Cached GPU shader Ceramic drawable (porcelain Light / obsidian Dark) with zero per-frame allocs. */
    static final class CeramicChromeDrawable extends Drawable {
        private final boolean isDark;
        private final boolean isCardSurface;
        private final float radiusPx;
        private final float strokePx;
        private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint catchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final RectF insetRect = new RectF();
        private final RectF catchRect = new RectF();

        CeramicChromeDrawable(
                boolean isDark, boolean isCardSurface, float radiusPx, float strokePx) {
            this.isDark = isDark;
            this.isCardSurface = isCardSurface;
            this.radiusPx = radiusPx;
            this.strokePx = Math.max(1f, strokePx);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(this.strokePx);
            catchPaint.setStyle(Paint.Style.STROKE);
            catchPaint.setStrokeWidth(this.strokePx);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            super.onBoundsChange(b);
            if (b.width() <= 0 || b.height() <= 0) return;
            rect.set(b.left, b.top, b.right, b.bottom);
            float half = strokePx * 0.5f;
            insetRect.set(b.left + half, b.top + half, b.right - half, b.bottom - half);
            float inset2 = strokePx * 1.5f;
            catchRect.set(b.left + inset2, b.top + inset2, b.right - inset2, b.bottom - inset2);

            int[] baseColors;
            if (isDark) {
                baseColors =
                        isCardSurface
                                ? new int[] {0xFC242938, 0xFC1A1E2A, 0xFC131620}
                                : new int[] {0xF4292F40, 0xF51C202D, 0xF8131620};
            } else {
                baseColors =
                        isCardSurface
                                ? new int[] {0xFDFFFFFF, 0xFDF6F8FC, 0xFDEBF0F8}
                                : new int[] {0xFAFFFFFF, 0xF6F3F6FB, 0xF4E3EAF4};
            }
            basePaint.setShader(
                    new LinearGradient(
                            b.left,
                            b.top,
                            b.left + b.width() * 0.35f,
                            b.bottom,
                            baseColors,
                            new float[] {0f, 0.52f, 1f},
                            Shader.TileMode.CLAMP));

            sheenPaint.setShader(
                    new LinearGradient(
                            b.left,
                            b.top,
                            b.left + b.width() * 0.55f,
                            b.top + b.height() * 0.65f,
                            isDark
                                    ? new int[] {0x24FFFFFF, 0x0AFFFFFF, Color.TRANSPARENT}
                                    : new int[] {0x6EFFFFFF, 0x26FFFFFF, Color.TRANSPARENT},
                            new float[] {0f, 0.38f, 1f},
                            Shader.TileMode.CLAMP));

            rimPaint.setShader(
                    new LinearGradient(
                            0f,
                            b.top,
                            0f,
                            b.bottom,
                            isDark ? 0x4CFFFFFF : 0xFFFFFFFF,
                            isDark ? 0x18FFFFFF : 0x2A0F172A,
                            Shader.TileMode.CLAMP));

            catchPaint.setShader(
                    new LinearGradient(
                            b.left,
                            b.top,
                            b.right,
                            b.top,
                            new int[] {
                                Color.TRANSPARENT,
                                isDark ? 0x42FFFFFF : 0xCCFFFFFF,
                                isDark ? 0x20FFFFFF : 0x7AFFFFFF,
                                Color.TRANSPARENT
                            },
                            new float[] {0.06f, 0.30f, 0.70f, 0.94f},
                            Shader.TileMode.CLAMP));
        }

        @Override
        public void draw(Canvas canvas) {
            if (rect.isEmpty()) return;
            float r = Math.min(radiusPx, Math.min(rect.width(), rect.height()) * 0.5f);
            canvas.drawRoundRect(rect, r, r, basePaint);
            canvas.drawRoundRect(rect, r, r, sheenPaint);
            canvas.drawRoundRect(insetRect, r, r, rimPaint);
            canvas.save();
            canvas.clipRect(rect.left, rect.top, rect.right, rect.top + rect.height() * 0.38f);
            float cr = Math.max(1f, r - strokePx);
            canvas.drawRoundRect(catchRect, cr, cr, catchPaint);
            canvas.restore();
        }

        @Override
        public void getOutline(Outline outline) {
            if (Build.VERSION.SDK_INT >= 21) {
                Rect b = getBounds();
                if (!b.isEmpty()) {
                    float r = Math.min(radiusPx, Math.min(b.width(), b.height()) * 0.5f);
                    outline.setRoundRect(b, r);
                }
            }
        }

        @Override
        public void setAlpha(int alpha) {
            basePaint.setAlpha(alpha);
            sheenPaint.setAlpha(alpha);
            rimPaint.setAlpha(alpha);
            catchPaint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
            basePaint.setColorFilter(cf);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /** Ultra-fine {@code 0.5dp} pixel width (at least {@code 1px}). */
    static int hairlinePx(MainActivity a) {
        float density =
                a != null && a.getResources() != null
                        ? a.getResources().getDisplayMetrics().density
                        : 2f;
        return Math.max(1, Math.round(density * 0.5f));
    }

    /** Enables API 31+ hardware window background/behind blur safely; no-op on API 23-30. */
    static void applyWindowBlurIfSupported(
            Window window, boolean reducedTransparency, int radiusPx) {
        if (window == null || Build.VERSION.SDK_INT < 31) return;
        try {
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (reducedTransparency || radiusPx <= 0) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                window.setBackgroundBlurRadius(0);
                if (attrs != null) {
                    attrs.setBlurBehindRadius(0);
                    window.setAttributes(attrs);
                }
            } else {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                window.setBackgroundBlurRadius(radiusPx);
                if (attrs != null) {
                    attrs.setBlurBehindRadius(radiusPx);
                    window.setAttributes(attrs);
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
