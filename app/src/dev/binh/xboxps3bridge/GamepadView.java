package dev.binh.xboxps3bridge;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;

/**
 * Custom live gamepad visualizer showing sticks (with deadzone ring),
 * LT/RT fill bars, LB/RB, D-Pad, A/B/X/Y (with PS3 symbol hints), Back, Start, and PS/Guide.
 */
public final class GamepadView extends View {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private Models.SlotInfo slot;
    private int accent = Ui.GREEN;
    private int deadzone = 2500;
    private boolean connected = false;

    public GamepadView(Context context) {
        super(context);
        stroke.setStyle(Paint.Style.STROKE);
        dash.setStyle(Paint.Style.STROKE);
        dash.setPathEffect(new DashPathEffect(new float[]{8f, 6f}, 0f));
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        subText.setTextAlign(Paint.Align.CENTER);
    }

    public void update(Models.SlotInfo s, int playerAccent, int dz) {
        this.slot = s;
        this.accent = playerAccent;
        this.deadzone = Math.max(0, Math.min(12000, dz));
        this.connected = (s != null && s.connected);
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = Math.round(w * 0.86f);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;

        float dp = getResources().getDisplayMetrics().density;
        int b0 = connected ? slot.btn0 : 0;
        int b1 = connected ? slot.btn1 : 0;
        int tl = connected ? slot.tl : 0;
        int tr = connected ? slot.tr : 0;
        int lx = connected ? slot.lx : 0;
        int ly = connected ? slot.ly : 0;
        int rx = connected ? slot.rx : 0;
        int ry = connected ? slot.ry : 0;

        // Subtle outer gamepad shell backdrop
        rect.set(0.03f * w, 0.21f * h, 0.97f * w, 0.95f * h);
        fill.setColor(0xFF10161F);
        c.drawRoundRect(rect, 28 * dp, 28 * dp, fill);
        stroke.setColor(connected ? Ui.withAlpha(accent, 90) : Ui.BORDER_SOFT);
        stroke.setStrokeWidth(1.5f * dp);
        c.drawRoundRect(rect, 28 * dp, 28 * dp, stroke);

        // Top triggers & bumpers
        drawTrigger(c, 0.04f * w, 0.04f * h, 0.24f * w, 0.155f * h, "LT / L2", tl, dp);
        drawBumper(c, 0.27f * w, 0.04f * h, 0.44f * w, 0.155f * h, "LB / L1", (b1 & 0x01) != 0, dp);
        drawBumper(c, 0.56f * w, 0.04f * h, 0.73f * w, 0.155f * h, "RB / R1", (b1 & 0x02) != 0, dp);
        drawTrigger(c, 0.76f * w, 0.04f * h, 0.96f * w, 0.155f * h, "RT / R2", tr, dp);

        // Left stick (upper-left, Xbox offset layout)
        drawStick(c, 0.21f * w, 0.42f * h, 0.132f * w, lx, ly, (b0 & 0x40) != 0, "L3", dp);

        // Center: PS/Xbox Guide + Back + Start
        boolean psOn = (b1 & 0x04) != 0;
        float psX = 0.50f * w, psY = 0.36f * h, psR = 0.068f * w;
        if (psOn) {
            fill.setColor(Ui.withAlpha(accent, 65));
            c.drawCircle(psX, psY, psR * 1.32f, fill);
        }
        fill.setColor(psOn ? accent : Ui.SURFACE);
        c.drawCircle(psX, psY, psR, fill);
        stroke.setColor(psOn ? Ui.TEXT : Ui.BORDER);
        stroke.setStrokeWidth(1.6f * dp);
        c.drawCircle(psX, psY, psR, stroke);
        text.setColor(psOn ? 0xFF06100A : (connected ? Ui.TEXT : Ui.TEXT_DIM));
        text.setTextSize(11f * dp);
        c.drawText("PS", psX, psY + 4f * dp, text);

        drawMiniPill(c, 0.42f * w, 0.525f * h, 0.066f * w, 0.029f * w, "SEL", (b0 & 0x20) != 0, dp);
        drawMiniPill(c, 0.58f * w, 0.525f * h, 0.066f * w, 0.029f * w, "STR", (b0 & 0x10) != 0, dp);

        // Face buttons diamond (upper-right)
        float fx = 0.79f * w, fy = 0.42f * h;
        float fd = 0.086f * w, fr = 0.050f * w;
        drawFace(c, fx, fy - fd, fr, "Y", "△", Ui.AMBER, (b1 & 0x80) != 0, dp);
        drawFace(c, fx, fy + fd, fr, "A", "×", Ui.GREEN, (b1 & 0x10) != 0, dp);
        drawFace(c, fx - fd, fy, fr, "X", "□", Ui.BLUE, (b1 & 0x40) != 0, dp);
        drawFace(c, fx + fd, fy, fr, "B", "○", Ui.RED, (b1 & 0x20) != 0, dp);

        // D-Pad (lower-left)
        drawDpad(c, 0.34f * w, 0.75f * h, 0.095f * w, 0.031f * w,
                (b0 & 0x01) != 0, (b0 & 0x02) != 0, (b0 & 0x04) != 0, (b0 & 0x08) != 0, dp);

        // Right stick (lower-right)
        drawStick(c, 0.66f * w, 0.75f * h, 0.132f * w, rx, ry, (b0 & 0x80) != 0, "R3", dp);
    }

    private void drawTrigger(Canvas c, float l, float t, float r, float b, String label, int val, float dp) {
        rect.set(l, t, r, b);
        fill.setColor(Ui.SURFACE);
        c.drawRoundRect(rect, 9 * dp, 9 * dp, fill);
        if (val > 0) {
            float frac = Math.min(1f, val / 255f);
            rect.set(l, t, l + (r - l) * frac, b);
            fill.setColor(Ui.withAlpha(accent, 190));
            c.drawRoundRect(rect, 9 * dp, 9 * dp, fill);
        }
        rect.set(l, t, r, b);
        stroke.setColor(val > 10 ? accent : Ui.BORDER);
        stroke.setStrokeWidth(1.2f * dp);
        c.drawRoundRect(rect, 9 * dp, 9 * dp, stroke);

        text.setColor(connected ? Ui.TEXT : Ui.TEXT_DIM);
        text.setTextSize(10f * dp);
        String txt = val > 5 ? label + " " + (val * 100 / 255) + "%" : label;
        c.drawText(txt, (l + r) * 0.5f, (t + b) * 0.5f + 3.5f * dp, text);
    }

    private void drawBumper(Canvas c, float l, float t, float r, float b, String label, boolean on, float dp) {
        rect.set(l, t, r, b);
        fill.setColor(on ? accent : Ui.SURFACE);
        c.drawRoundRect(rect, 9 * dp, 9 * dp, fill);
        stroke.setColor(on ? Ui.TEXT : Ui.BORDER);
        stroke.setStrokeWidth(1.2f * dp);
        c.drawRoundRect(rect, 9 * dp, 9 * dp, stroke);

        text.setColor(on ? 0xFF06100A : (connected ? Ui.TEXT : Ui.TEXT_DIM));
        text.setTextSize(10f * dp);
        c.drawText(label, (l + r) * 0.5f, (t + b) * 0.5f + 3.5f * dp, text);
    }

    private void drawMiniPill(Canvas c, float cx, float cy, float hw, float hh, String label, boolean on, float dp) {
        rect.set(cx - hw, cy - hh, cx + hw, cy + hh);
        fill.setColor(on ? accent : Ui.SURFACE);
        c.drawRoundRect(rect, hh, hh, fill);
        stroke.setColor(on ? Ui.TEXT : Ui.BORDER);
        stroke.setStrokeWidth(1.2f * dp);
        c.drawRoundRect(rect, hh, hh, stroke);

        text.setColor(on ? 0xFF06100A : (connected ? Ui.TEXT_SEC : Ui.TEXT_DIM));
        text.setTextSize(8.5f * dp);
        c.drawText(label, cx, cy + 3f * dp, text);
    }

    private void drawStick(Canvas c, float cx, float cy, float r, int x, int y, boolean click, String label, float dp) {
        fill.setColor(click ? Ui.withAlpha(accent, 55) : Ui.BG);
        c.drawCircle(cx, cy, r, fill);
        stroke.setColor(click ? accent : Ui.BORDER);
        stroke.setStrokeWidth((click ? 2.2f : 1.4f) * dp);
        c.drawCircle(cx, cy, r, stroke);

        // Crosshairs
        stroke.setColor(0xFF1F2A38);
        stroke.setStrokeWidth(1f * dp);
        c.drawLine(cx - r * 0.85f, cy, cx + r * 0.85f, cy, stroke);
        c.drawLine(cx, cy - r * 0.85f, cx, cy + r * 0.85f, stroke);

        // Deadzone ring
        if (deadzone > 0) {
            float dzR = r * (deadzone / 32768f);
            dash.setColor(Ui.withAlpha(accent, 110));
            dash.setStrokeWidth(1f * dp);
            c.drawCircle(cx, cy, dzR, dash);
        }

        // Thumb position (X360W y is +UP, screen y is +DOWN)
        float nx = Math.max(-1f, Math.min(1f, x / 32767f));
        float ny = Math.max(-1f, Math.min(1f, -y / 32767f));
        float mag = (float) Math.hypot(nx, ny);
        if (mag > 1f) { nx /= mag; ny /= mag; }
        float px = cx + nx * (r * 0.78f);
        float py = cy + ny * (r * 0.78f);

        fill.setColor(connected ? accent : Ui.TEXT_DIM);
        c.drawCircle(px, py, r * 0.24f, fill);
        if (click) {
            text.setColor(Ui.TEXT);
            text.setTextSize(9f * dp);
            c.drawText(label, cx, cy - r - 4 * dp, text);
        }
    }

    private void drawFace(Canvas c, float cx, float cy, float r, String xbox, String ps, int color, boolean on, float dp) {
        fill.setColor(on ? color : Ui.SURFACE);
        c.drawCircle(cx, cy, r, fill);
        stroke.setColor(on ? Ui.TEXT : Ui.withAlpha(color, connected ? 170 : 60));
        stroke.setStrokeWidth(1.5f * dp);
        c.drawCircle(cx, cy, r, stroke);

        text.setColor(on ? 0xFF06100A : (connected ? color : Ui.TEXT_DIM));
        text.setTextSize(10.5f * dp);
        c.drawText(xbox, cx, cy + 1f * dp, text);

        subText.setColor(on ? 0xFF06100A : Ui.TEXT_DIM);
        subText.setTextSize(7.5f * dp);
        c.drawText(ps, cx, cy + 9.5f * dp, subText);
    }

    private void drawDpad(Canvas c, float cx, float cy, float arm, float hw,
                          boolean up, boolean down, boolean left, boolean right, float dp) {
        fill.setColor(Ui.SURFACE);
        stroke.setColor(Ui.BORDER);
        stroke.setStrokeWidth(1.2f * dp);
        rect.set(cx - hw, cy - arm, cx + hw, cy + arm);
        c.drawRoundRect(rect, 5 * dp, 5 * dp, fill);
        c.drawRoundRect(rect, 5 * dp, 5 * dp, stroke);
        rect.set(cx - arm, cy - hw, cx + arm, cy + hw);
        c.drawRoundRect(rect, 5 * dp, 5 * dp, fill);
        c.drawRoundRect(rect, 5 * dp, 5 * dp, stroke);

        fill.setColor(accent);
        if (up) {
            rect.set(cx - hw + 1.5f * dp, cy - arm + 1.5f * dp, cx + hw - 1.5f * dp, cy - hw * 0.4f);
            c.drawRoundRect(rect, 4 * dp, 4 * dp, fill);
        }
        if (down) {
            rect.set(cx - hw + 1.5f * dp, cy + hw * 0.4f, cx + hw - 1.5f * dp, cy + arm - 1.5f * dp);
            c.drawRoundRect(rect, 4 * dp, 4 * dp, fill);
        }
        if (left) {
            rect.set(cx - arm + 1.5f * dp, cy - hw + 1.5f * dp, cx - hw * 0.4f, cy + hw - 1.5f * dp);
            c.drawRoundRect(rect, 4 * dp, 4 * dp, fill);
        }
        if (right) {
            rect.set(cx + hw * 0.4f, cy - hw + 1.5f * dp, cx + arm - 1.5f * dp, cy + hw - 1.5f * dp);
            c.drawRoundRect(rect, 4 * dp, 4 * dp, fill);
        }
        fill.setColor(Ui.BG);
        c.drawCircle(cx, cy, hw * 0.35f, fill);
    }
}
