package io.github.salazarprime.phonemirror;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.TextView;

/** Shared look for the two screens: a dark green palette, built in code. */
final class Ui {
    static final int BACKGROUND = 0xFF061512;
    static final int SURFACE = 0xFF0E231D;
    static final int SURFACE_HIGH = 0xFF173A2F;
    static final int ACCENT = 0xFF93DCB4;
    static final int ON_ACCENT = 0xFF06281B;
    static final int TEXT = 0xFFF0FDF6;
    static final int TEXT_SECONDARY = 0xFFA2BBB0;
    static final int WARNING = 0xFFF2C879;
    private static final int RIPPLE = 0x3393DCB4;

    private Ui() {
    }

    static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }

    /** A filled rounded rectangle that ripples when pressed. */
    static Drawable card(Context context, int color, float radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radiusDp));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(context, radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(RIPPLE), shape, mask);
    }

    static TextView text(Context context, CharSequence content, float sizeSp, int color) {
        TextView view = new TextView(context);
        view.setText(content);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        return view;
    }

    /** A pill button; {@code primary} fills it with the accent colour. */
    static TextView button(Context context, CharSequence label, boolean primary) {
        TextView view = text(context, label, 15, primary ? ON_ACCENT : ACCENT);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(context, 48));
        view.setPadding(dp(context, 22), 0, dp(context, 22), 0);
        view.setBackground(card(context, primary ? ACCENT : SURFACE_HIGH, 24));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }
}
