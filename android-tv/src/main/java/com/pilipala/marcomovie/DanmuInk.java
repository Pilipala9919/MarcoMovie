// SPDX-License-Identifier: GPL-3.0-only
package com.pilipala.marcomovie;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;

/** One gradient per occupied layout slot. Move the canvas, not the shader, as text scrolls. */
final class DanmuInk {
    private DanmuColors colors = DanmuColors.DEFAULT;
    private final int capacity;
    private Shader[] shaders;
    private float[] widths;
    private int[] stops;

    DanmuInk(int capacity) {
        this.capacity = capacity;
    }

    void configure(DanmuColors next) {
        if (colors.mode == next.mode && colors.hex.equals(next.hex)) return;
        colors = next;
        if (next.mode == DanmuColors.GRADIENT) {
            shaders = new Shader[capacity];
            widths = new float[capacity];
            stops = next.gradientStops();
        } else {
            shaders = null;
            widths = null;
            stops = null;
        }
    }

    void draw(
            Canvas canvas,
            Paint paint,
            int slot,
            int ordinal,
            String text,
            float x,
            float y,
            float width,
            int source,
            int alpha) {
        paint.setColor(colors.color(source, ordinal));
        paint.setAlpha(alpha);
        if (shaders == null || !(width > 0)) {
            paint.setShader(null);
            canvas.drawText(text, x, y, paint);
            return;
        }
        if (shaders[slot] == null || widths[slot] != width) {
            shaders[slot] = new LinearGradient(0, 0, width, 0, stops, null, Shader.TileMode.CLAMP);
            widths[slot] = width;
        }
        int save = canvas.save();
        canvas.translate(x, y);
        paint.setShader(shaders[slot]);
        canvas.drawText(text, 0, 0, paint);
        paint.setShader(null);
        canvas.restoreToCount(save);
    }
}
