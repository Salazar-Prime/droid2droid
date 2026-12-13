package io.github.salazarprime.droid2droid;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.ImageView;

/**
 * A small round button that floats over the picture. It fades when left alone, can be
 * dragged out of the way, comes to rest against the nearer side and remembers where it
 * was put. A tap, not a drag, clicks it.
 */
final class FloatingButton extends ImageView {
    private static final String PREFERENCES = "floating_button";
    private static final String KEY_RIGHT = "right";
    private static final String KEY_HEIGHT = "height";
    private static final float RESTING_ALPHA = 0.45f;
    private static final long REST_AFTER_MS = 2_500;

    private final SharedPreferences preferences;
    private final int size;
    private final int margin;
    private final int touchSlop;
    private final Runnable rest = () -> animate().alpha(RESTING_ALPHA).setDuration(300);
    private boolean onRight;
    /** How far down its side it sits: 0 at the top, 1 at the bottom. */
    private float height;
    private float downRawX;
    private float downRawY;
    private float downX;
    private float downY;
    private boolean dragging;

    FloatingButton(Context context, int icon, CharSequence description) {
        super(context);
        preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        onRight = preferences.getBoolean(KEY_RIGHT, true);
        height = Math.max(0f, Math.min(1f, preferences.getFloat(KEY_HEIGHT, 0.5f)));
        size = Ui.dp(context, 44);
        margin = Ui.dp(context, 8);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();

        // Dark green glass with a mint rim, so it shows on both bright and dark pictures.
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(0xD90E2F28);
        shape.setStroke(Ui.dp(context, 1), 0xB3A8F2CC);
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        setBackground(new RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), shape, mask));
        setImageResource(icon);
        setScaleType(ScaleType.CENTER);
        setContentDescription(description);
        setFocusable(true);
        setAlpha(RESTING_ALPHA);
    }

    /** The side of the square this button wants to be laid out with. */
    int size() {
        return size;
    }

    /** Puts the button where it was last left; call when the space around it changes size. */
    void place() {
        View parent = (View) getParent();
        if (parent == null || parent.getWidth() <= 0 || parent.getHeight() <= 0) return;
        animate().cancel();
        setAlpha(RESTING_ALPHA);
        setX(sideX(parent));
        setY(margin + height * lowest(parent));
    }

    private float sideX(View parent) {
        return onRight ? parent.getWidth() - size - margin : margin;
    }

    /** The furthest the button can travel down from the top margin. */
    private float lowest(View parent) {
        return Math.max(0, parent.getHeight() - size - 2 * margin);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        View parent = (View) getParent();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                removeCallbacks(rest);
                animate().cancel();
                setAlpha(1f);
                downRawX = event.getRawX();
                downRawY = event.getRawY();
                downX = getX();
                downY = getY();
                dragging = false;
                setPressed(true);
                return true;
            case MotionEvent.ACTION_MOVE: {
                float movedX = event.getRawX() - downRawX;
                float movedY = event.getRawY() - downRawY;
                if (!dragging && Math.hypot(movedX, movedY) > touchSlop) {
                    dragging = true;
                    setPressed(false);
                }
                if (dragging) {
                    setX(Math.max(margin, Math.min(parent.getWidth() - size - margin, downX + movedX)));
                    setY(Math.max(margin, Math.min(margin + lowest(parent), downY + movedY)));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                setPressed(false);
                if (dragging) {
                    settle(parent);
                } else {
                    // A touch that caught the button still sliding to its side stopped it there.
                    setX(sideX(parent));
                    if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
                }
                dragging = false;
                postDelayed(rest, REST_AFTER_MS);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    /** Slides to the nearer side and remembers the spot. */
    private void settle(View parent) {
        onRight = getX() + size / 2f > parent.getWidth() / 2f;
        float lowest = lowest(parent);
        height = lowest > 0 ? Math.max(0f, Math.min(1f, (getY() - margin) / lowest)) : 0.5f;
        preferences.edit().putBoolean(KEY_RIGHT, onRight).putFloat(KEY_HEIGHT, height).apply();
        animate().x(sideX(parent)).setDuration(150);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(rest);
        super.onDetachedFromWindow();
    }
}
