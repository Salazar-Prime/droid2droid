package io.github.salazarprime.droid2droid;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.TextView;

/**
 * Shared look for the two screens, built in code: forest green, mint and a little gold.
 * The colours come from res/values/colors.xml (light) and res/values-night/colors.xml (dark),
 * so a screen gets the palette of whichever of the two its context resolves.
 */
final class Ui {
    /** The page behind everything. */
    final int canvas;
    /** Cards and quiet buttons that sit on the canvas. */
    final int surface;
    /** Recessed cards: instructions, and phones that cannot be opened right now. */
    final int field;
    final int ink;
    final int inkSecondary;
    /** The outline of cards. */
    final int stroke;
    /** The accent: headings, phones that are ready, filled buttons. */
    final int mint;
    final int onMint;
    /** A small mark for what is on the Wi-Fi right now. */
    final int gold;
    final int danger;
    private final int ripple;
    private final Context context;

    Ui(Context context) {
        this.context = context;
        canvas = context.getColor(R.color.canvas);
        surface = context.getColor(R.color.surface);
        field = context.getColor(R.color.field);
        ink = context.getColor(R.color.ink);
        inkSecondary = context.getColor(R.color.ink_secondary);
        stroke = context.getColor(R.color.stroke);
        mint = context.getColor(R.color.mint);
        onMint = context.getColor(R.color.on_mint);
        gold = context.getColor(R.color.gold);
        danger = context.getColor(R.color.danger);
        ripple = context.getColor(R.color.ripple);
    }

    static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                context.getResources().getDisplayMetrics()));
    }

    /** An outlined rounded rectangle that ripples when pressed. */
    Drawable card(int color, float radiusDp) {
        return card(color, stroke, radiusDp);
    }

    private Drawable card(int color, int outline, float radiusDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radiusDp));
        if (outline != 0) shape.setStroke(dp(context, 1), outline);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(context, radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(ripple), shape, mask);
    }

    /** A small filled circle, for the start of a line of text. */
    Drawable dot(int color, float sizeDp) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.OVAL);
        shape.setColor(color);
        shape.setSize(dp(context, sizeDp), dp(context, sizeDp));
        return shape;
    }

    TextView text(CharSequence content, float sizeSp, int color) {
        TextView view = new TextView(context);
        view.setText(content);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        return view;
    }

    /** A pill button; {@code primary} fills it with mint. */
    TextView button(CharSequence label, boolean primary) {
        TextView view = text(label, 15, primary ? onMint : mint);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(context, 48));
        view.setPadding(dp(context, 22), 0, dp(context, 22), 0);
        view.setBackground(primary ? card(mint, 0, 24) : card(surface, 24));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }
}
