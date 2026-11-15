package com.pearlite.remote;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Small UI toolkit: dp/sp helpers, Pear Lite palette, type, rounded / ripple
 * backgrounds and view factories. Everything is built in code (no AndroidX).
 */
final class Ui {
    // Pear Lite palette (mirrors src/mini.html).
    static final int BG_PAGE = 0xFF171717;
    static final int BG_PLAYER = 0xFF202020;
    static final int BG_SURFACE = 0xFF262626;
    static final int BG_SURFACE_HI = 0xFF2E2E2E;
    static final int BG_INPUT = 0xFF1A1A1A;
    static final int STROKE = 0xFF3A3A3A;
    static final int ACCENT = 0xFFFF0033;
    static final int TEXT = 0xFFFFFFFF;
    static final int TEXT_DIM = 0xFFAAAAAA;
    static final int TEXT_FAINT = 0xFF777777;
    static final int ERROR_BG = 0xFF3A1D22;
    static final int ERROR_TEXT = 0xFFFFB3C0;
    /** Connection dot: green when reachable, amber when retrying. */
    static final int DOT_OK = 0xFF3DDC84;
    static final int DOT_WARN = 0xFFE0A83A;
    static final String SANS = "sans-serif";
    static final String SANS_MEDIUM = "sans-serif-medium";

    private Ui() {
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout row(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    static TextView text(Context context, String value, float sizeSp, int color, boolean medium) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(medium ? SANS_MEDIUM : SANS, Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        return view;
    }

    /** Time labels use tabular figures so digits do not jitter while playing. */
    static TextView timeText(Context context, float sizeSp, int color) {
        TextView view = text(context, "0:00", sizeSp, color, false);
        view.setFontFeatureSettings("'tnum' 1");
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    static ImageView icon(Context context, int drawableRes, int sizeDp) {
        ImageView view = new ImageView(context);
        view.setImageResource(drawableRes);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp)));
        return view;
    }

    static Drawable solid(int color, float radiusDp, Context context) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(context, radiusDp));
        return drawable;
    }

    static GradientDrawable stroke(int fill, int strokeColor, float radiusDp, float strokeDp, Context context) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(context, radiusDp));
        drawable.setStroke(Math.max(1, dp(context, strokeDp)), strokeColor);
        return drawable;
    }

    static GradientDrawable circle(int color) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.OVAL);
        drawable.setColor(color);
        return drawable;
    }

    static GradientDrawable gradient(int topColor, int bottomColor, float radiusDp, Context context) {
        GradientDrawable drawable = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{topColor, bottomColor});
        drawable.setCornerRadius(dp(context, radiusDp));
        return drawable;
    }

    static RippleDrawable ripple(int fill, float radiusDp, Context context) {
        GradientDrawable content = new GradientDrawable();
        content.setColor(fill);
        content.setCornerRadius(dp(context, radiusDp));
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(context, radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, mask);
    }

    static RippleDrawable rippleStroke(int fill, int strokeColor, float radiusDp, Context context) {
        GradientDrawable content = stroke(fill, strokeColor, radiusDp, 1, context);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(context, radiusDp));
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), content, mask);
    }

    static RippleDrawable circleRipple(Context context, int contentColor) {
        GradientDrawable mask = new GradientDrawable();
        mask.setShape(GradientDrawable.OVAL);
        mask.setColor(0xFFFFFFFF);
        Drawable content = contentColor == 0 ? null : circle(contentColor);
        return new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), content, mask);
    }

    /** Circular icon button with a 44dp touch target by default. */
    static ImageView iconButton(Context context, int drawableRes, int tint, int outerDp, int iconDp) {
        ImageView view = new ImageView(context);
        view.setImageResource(drawableRes);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (tint != 0) {
            view.setColorFilter(tint);
        }
        int padding = Math.max(0, (outerDp - iconDp) / 2);
        view.setPadding(dp(context, padding), dp(context, padding), dp(context, padding), dp(context, padding));
        view.setBackground(circleRipple(context, 0));
        view.setClickable(true);
        view.setFocusable(true);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(context, outerDp), dp(context, outerDp)));
        return view;
    }

    static TextView button(Context context, String label, boolean filled) {
        TextView view = text(context, label, 13.5f, filled ? 0xFFFFFFFF : TEXT, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(context, 18), dp(context, 10), dp(context, 18), dp(context, 10));
        view.setBackground(filled ? ripple(ACCENT, 10, context) : rippleStroke(0x00000000, STROKE, 10, context));
        view.setClickable(true);
        view.setFocusable(true);
        return view;
    }

    static View spacer(Context context, int heightDp) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, heightDp)));
        return view;
    }

    static View horizontalSpace(Context context, int widthDp) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(dp(context, widthDp), ViewGroup.LayoutParams.MATCH_PARENT));
        return view;
    }

    static View flexibleSpace(Context context) {
        View view = new View(context);
        view.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return view;
    }

    static void margins(View view, int leftDp, int topDp, int rightDp, int bottomDp) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
            Context context = view.getContext();
            margins.setMargins(dp(context, leftDp), dp(context, topDp), dp(context, rightDp), dp(context, bottomDp));
            view.setLayoutParams(margins);
        }
    }

    static void padding(View view, int leftDp, int topDp, int rightDp, int bottomDp) {
        Context context = view.getContext();
        view.setPadding(dp(context, leftDp), dp(context, topDp), dp(context, rightDp), dp(context, bottomDp));
    }

    /** Edge-to-edge (enforced on Android 15 / targetSdk 35) needs system bar padding. */
    static void applyWindowInsets(final View view) {
        final int baseLeft = view.getPaddingLeft();
        final int baseTop = view.getPaddingTop();
        final int baseRight = view.getPaddingRight();
        final int baseBottom = view.getPaddingBottom();
        view.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                int left = insets.getSystemWindowInsetLeft();
                int top = insets.getSystemWindowInsetTop();
                int right = insets.getSystemWindowInsetRight();
                int bottom = insets.getSystemWindowInsetBottom();
                v.setPadding(baseLeft + left, baseTop + top, baseRight + right, baseBottom + bottom);
                return insets;
            }
        });
        view.requestApplyInsets();
    }

    static String formatTime(double seconds) {
        if (Double.isNaN(seconds) || Double.isInfinite(seconds) || seconds < 0) {
            seconds = 0;
        }
        long total = (long) Math.floor(seconds);
        long hours = total / 3600;
        long minutes = (total / 60) % 60;
        long secs = total % 60;
        if (hours > 0) {
            return String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, secs);
        }
        return String.format(java.util.Locale.US, "%d:%02d", minutes, secs);
    }

    static int clampInt(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    static double clampDouble(double value, double min, double max) {
        return value < min ? min : (value > max ? max : value);
    }
}
