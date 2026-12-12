package com.pilipala.marcomovie;

import android.text.Layout;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Equally spaced actions; actual label widths (including font scale) decide when to stack. */
final class MobileActionRow extends LinearLayout {
    private final int gap;
    private final int minTouch;

    MobileActionRow(MainActivity a) {
        super(a);
        gap = a.dp(8);
        minTouch = a.dp(48);
        setGravity(Gravity.CENTER);
        setBaselineAligned(false);
    }

    void addAction(TextView label) {
        label.setSingleLine(false);
        label.setMaxLines(2);
        label.setGravity(Gravity.CENTER);
        label.setMinWidth(0);
        label.setMinimumWidth(0);
        label.setMinHeight(minTouch);
        label.setMinimumHeight(minTouch);
        addView(label, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
    }

    static boolean needsStack(int width, int visible, int largest, int gap) {
        return visible > 1 && (long) largest * visible + (long) gap * (visible - 1) > width;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int visible = 0, largest = minTouch;
        for (int i = 0; i < getChildCount(); i++) {
            TextView label = (TextView) getChildAt(i);
            if (label.getVisibility() == View.GONE) continue;
            visible++;
            int needed =
                    (int) Math.ceil(Layout.getDesiredWidth(label.getText(), label.getPaint()))
                            + label.getCompoundPaddingLeft()
                            + label.getCompoundPaddingRight();
            largest = Math.max(largest, needed);
        }
        int width = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
        boolean stack =
                MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED
                        && needsStack(width, visible, largest, gap);
        setOrientation(stack ? VERTICAL : HORIZONTAL);
        boolean first = true;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == View.GONE) continue;
            LayoutParams lp = (LayoutParams) child.getLayoutParams();
            lp.width = stack ? LayoutParams.MATCH_PARENT : 0;
            lp.weight = stack ? 0f : 1f;
            int inset = !first && !stack ? gap : 0;
            lp.leftMargin = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 0 : inset;
            lp.rightMargin = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? inset : 0;
            lp.topMargin = !first && stack ? gap : 0;
            first = false;
        }
        super.onMeasure(widthSpec, heightSpec);
    }
}
