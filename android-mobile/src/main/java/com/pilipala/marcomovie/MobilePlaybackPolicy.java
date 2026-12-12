package com.pilipala.marcomovie;

/** Pure decisions shared by the settings, detail screen and playback lifecycle. */
final class MobilePlaybackPolicy {
    private MobilePlaybackPolicy() {}

    static int detailTapMode(int preference, boolean inlineActive) {
        // In explicit-selection mode the primary action is hidden behind the inline stage.
        return preference == 2 && inlineActive ? 0 : preference;
    }

    static boolean autoPip(int api, boolean enabled, boolean active, boolean blocked) {
        return api >= 26 && enabled && active && !blocked;
    }

    static boolean enterOnLeave(int api, boolean eligible) {
        return eligible && api >= 26 && api < 31;
    }

    static float windowBrightness(boolean remember, float saved) {
        return remember && saved >= .02f && saved <= 1f
                ? saved
                : android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    }
}
