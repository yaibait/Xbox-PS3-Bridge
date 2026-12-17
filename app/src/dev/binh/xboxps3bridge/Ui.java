package dev.binh.xboxps3bridge;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class Ui {
    public static final int BG = 0xFF0B0F14;
    public static final int NAV_BG = 0xFF0F141B;
    public static final int CARD = 0xFF141A22;
    public static final int CARD_MUTED = 0xFF10151C;
    public static final int SURFACE = 0xFF1C2430;
    public static final int BORDER = 0xFF232E3E;
    public static final int BORDER_SOFT = 0xFF1A222E;

    public static final int GREEN = 0xFF22C55E;
    public static final int GREEN_DARK = 0xFF14532D;
    public static final int GREEN_BG = 0x2622C55E;

    public static final int BLUE = 0xFF38BDF8;
    public static final int BLUE_BG = 0x2638BDF8;

    public static final int AMBER = 0xFFF59E0B;
    public static final int AMBER_BG = 0x26F59E0B;

    public static final int PURPLE = 0xFFA78BFA;
    public static final int RED = 0xFFEF4444;
    public static final int RED_BG = 0x26EF4444;

    public static final int TEXT = 0xFFF1F5F9;
    public static final int TEXT_SEC = 0xFF94A3B8;
    public static final int TEXT_DIM = 0xFF64748B;

    public static final int[] PLAYER_COLORS = new int[] { GREEN, BLUE, AMBER, PURPLE };

    public static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    public static GradientDrawable box(Context c, int fill, int stroke, float strokeDp, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(c, radiusDp));
        if (stroke != 0 && strokeDp > 0) {
            d.setStroke(Math.max(1, dp(c, strokeDp)), stroke);
        }
        return d;
    }

    public static GradientDrawable pill(Context c, int fill, int stroke) {
        return box(c, fill, stroke, stroke == 0 ? 0 : 1, 999);
    }

    public static GradientDrawable dot(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    public static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    public static TextView label(Context c, String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(c);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    public static TextView actionBtn(Context c, String text, int fill, int stroke, int textColor, float sp, int padV, int padH, float radius) {
        TextView tv = label(c, text, sp, textColor, true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(box(c, fill, stroke, stroke == 0 ? 0 : 1, radius));
        tv.setPadding(dp(c, padH), dp(c, padV), dp(c, padH), dp(c, padV));
        tv.setClickable(true);
        tv.setFocusable(true);
        return tv;
    }

    public static View vSpace(Context c, float dpVal) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, dpVal)));
        return v;
    }

    public static View hSpace(Context c, float dpVal) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(c, dpVal), 1));
        return v;
    }

    public static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(BORDER_SOFT);
        v.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(c, 1))));
        return v;
    }
}
