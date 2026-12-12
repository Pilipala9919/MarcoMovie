package com.pilipala.marcomovie;

/** Geometry of the laid-out HUD. Occlusion by a lock screen is not a viewport. */
final class MobileHudViewport {
    private MobileHudViewport() {}

    static final class Padding {
        final int left;
        final int top;
        final int right;
        final int bottom;

        Padding(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    static Padding fromLayout(
            int width,
            int height,
            int windowWidth,
            int windowHeight,
            int x,
            int y,
            int insetLeft,
            int insetTop,
            int insetRight,
            int insetBottom,
            int landscapeSideLimit,
            int portraitInsetLimit) {
        if (width <= 0 || height <= 0) return new Padding(0, 0, 0, 0);
        boolean portrait = width < height;
        int maxSide = Math.min(width / 4, portrait ? portraitInsetLimit : landscapeSideLimit);
        int maxHeight = Math.min(height / 4, portraitInsetLimit);
        int left = bounded(insetLeft, Math.max(0, x), maxSide);
        int right = bounded(insetRight, outerSpace(windowWidth, width, x), maxSide);
        if (!portrait) return new Padding(left, 0, right, 0);
        int top = bounded(insetTop, Math.max(0, y), maxHeight);
        int bottom = bounded(insetBottom, outerSpace(windowHeight, height, y), maxHeight);
        return new Padding(left, top, right, bottom);
    }

    private static int outerSpace(int windowSpan, int viewportSpan, int origin) {
        // A transient portrait-sized DecorView must not clip the wider landscape HUD.
        // Count only positive space already taken up outside the laid-out HUD.
        return (int) Math.max(0L, (long) windowSpan - viewportSpan - Math.max(0, origin));
    }

    private static int bounded(int inset, int alreadyOutside, int limit) {
        return Math.min(Math.max(0, limit), Math.max(0, Math.max(0, inset) - alreadyOutside));
    }
}
