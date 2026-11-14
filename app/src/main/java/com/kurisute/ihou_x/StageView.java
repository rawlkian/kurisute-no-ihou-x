package com.kurisute.ihou_x;

import android.content.Context;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

public class StageView extends FrameLayout {

    public final FrameLayout box;
    private float aspect = 16f / 9f;
    private boolean fill;
    private long multiDownAt;
    private boolean multiLongFired;

    public StageView(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
        box = new FrameLayout(context);
        box.setBackgroundColor(Color.BLACK);
        addView(box, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        setLongClickable(true);
    }

    public void setAspect(float value) {
        if (value > 0.2f && value < 5f) {
            aspect = value;
        }
        requestLayout();
    }

    public void setFill(boolean value) {
        if (fill == value) {
            return;
        }
        fill = value;
        requestLayout();
    }

    public float getAspect() {
        return aspect;
    }

    private int[] boxSize(int w, int h) {
        if (fill) {
            return new int[]{w, h};
        }
        int shortSide = Math.min(w, h);
        int boxH = shortSide;
        int boxW = Math.round(boxH * aspect);
        if (boxW > w) {
            boxW = w;
            boxH = Math.round(boxW / aspect);
        }
        if ((boxW & 1) == 1) {
            boxW--;
        }
        if ((boxH & 1) == 1) {
            boxH--;
        }
        return new int[]{boxW, boxH};
    }

    // Sizing the inner box here (instead of swapping LayoutParams from
    // onSizeChanged) keeps it correct across the portrait login -> landscape
    // game rotation, where a layout request issued during layout can be lost.
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        if (w > 0 && h > 0) {
            int[] size = boxSize(w, h);
            box.measure(MeasureSpec.makeMeasureSpec(size[0], MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(size[1], MeasureSpec.EXACTLY));
        }
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child != box) {
                measureChildWithMargins(child, widthMeasureSpec, 0, heightMeasureSpec, 0);
            }
        }
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int w = right - left;
        int h = bottom - top;
        if (w > 0 && h > 0) {
            int[] size = boxSize(w, h);
            int l = (w - size[0]) / 2;
            int t = (h - size[1]) / 2;
            box.layout(l, t, l + size[0], t + size[1]);
        }
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child == box || child.getVisibility() == GONE) {
                continue;
            }
            LayoutParams lp = (LayoutParams) child.getLayoutParams();
            int cw = child.getMeasuredWidth();
            int ch = child.getMeasuredHeight();
            int gravity = lp.gravity == -1 ? (Gravity.TOP | Gravity.START) : lp.gravity;
            int abs = Gravity.getAbsoluteGravity(gravity, getLayoutDirection());
            int hGravity = abs & Gravity.HORIZONTAL_GRAVITY_MASK;
            int vGravity = abs & Gravity.VERTICAL_GRAVITY_MASK;
            int childLeft;
            if (hGravity == Gravity.CENTER_HORIZONTAL) {
                childLeft = (w - cw) / 2 + lp.leftMargin - lp.rightMargin;
            } else if (hGravity == Gravity.RIGHT) {
                childLeft = w - cw - lp.rightMargin;
            } else {
                childLeft = lp.leftMargin;
            }
            int childTop;
            if (vGravity == Gravity.CENTER_VERTICAL) {
                childTop = (h - ch) / 2 + lp.topMargin - lp.bottomMargin;
            } else if (vGravity == Gravity.BOTTOM) {
                childTop = h - ch - lp.bottomMargin;
            } else {
                childTop = lp.topMargin;
            }
            child.layout(childLeft, childTop, childLeft + cw, childTop + ch);
        }
    }

    // Two-finger hold for 700ms is a hidden settings gesture; it works even when
    // the game covers the whole stage and no letterbox bars are visible.
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_POINTER_DOWN && ev.getPointerCount() == 2) {
            multiDownAt = SystemClock.uptimeMillis();
            multiLongFired = false;
        } else if (multiDownAt > 0 && action == MotionEvent.ACTION_POINTER_UP) {
            long held = SystemClock.uptimeMillis() - multiDownAt;
            if (!multiLongFired && held >= 700) {
                multiLongFired = true;
                multiDownAt = 0;
                performLongClick();
            } else {
                multiDownAt = 0;
            }
        } else if (action == MotionEvent.ACTION_UP) {
            multiDownAt = 0;
            multiLongFired = false;
        }
        return super.dispatchTouchEvent(ev);
    }
}
