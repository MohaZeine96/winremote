package com.example.winremote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/** One finger moves, tap clicks, two fingers scroll, two-finger tap right-clicks. */
public class TouchpadView extends View {
    public interface Cb { void move(float dx, float dy); void scroll(float dy); void click(String button); }
    public float sens = 1.6f;
    private final Cb cb;
    private final float d;
    private final Paint hint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float lx, ly, moved;
    private long t0;
    private int max;
    private boolean down;
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);

    public TouchpadView(Context c, Cb cb) {
        super(c);
        this.cb = cb;
        d = c.getResources().getDisplayMetrics().density;
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF1B2433, 0xFF121823});
        g.setCornerRadius(28 * d);
        g.setStroke((int) d, 0xFF252E3D);
        setBackground(g);
        hint.setColor(0xFF4A586D);
        hint.setTextSize(14 * d);
        hint.setTextAlign(Paint.Align.CENTER);
    }

    @Override protected void onDraw(Canvas c) {
        if (down) {   // soft glow that follows your finger
            glow.setShader(new RadialGradient(lx, ly, 80 * d, 0x554CC2FF, 0x004CC2FF, Shader.TileMode.CLAMP));
            c.drawCircle(lx, ly, 80 * d, glow);
        }
        c.drawText("Drag to move, tap to click", getWidth() / 2f, getHeight() / 2f, hint);
        c.drawText("Two fingers scroll, two-finger tap right-clicks", getWidth() / 2f, getHeight() / 2f + 22 * d, hint);
    }

    private void center(MotionEvent e, int skip) {
        float x = 0, y = 0; int n = 0;
        for (int i = 0; i < e.getPointerCount(); i++) { if (i == skip) continue; x += e.getX(i); y += e.getY(i); n++; }
        if (n > 0) { lx = x / n; ly = y / n; }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: requestUnbufferedDispatch(e); t0 = System.currentTimeMillis(); moved = 0; max = 1; center(e, -1); break;
            case MotionEvent.ACTION_POINTER_DOWN: max = Math.max(max, e.getPointerCount()); center(e, -1); break;
            case MotionEvent.ACTION_POINTER_UP: center(e, e.getActionIndex()); break;
            case MotionEvent.ACTION_MOVE: {
                float ox = lx, oy = ly;
                center(e, -1);
                float dx = (lx - ox) / d, dy = (ly - oy) / d;
                moved += Math.abs(dx) + Math.abs(dy);
                if (e.getPointerCount() == 1 && max == 1) {
                    float k = sens * (1 + Math.min((float) Math.hypot(dx, dy) / 12f, 2f));
                    cb.move(dx * k, dy * k);
                } else if (e.getPointerCount() > 1) cb.scroll(dy * 2);
                break;
            }
            case MotionEvent.ACTION_UP:
                if (moved < 10 && System.currentTimeMillis() - t0 < 300) {
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    cb.click(max > 1 ? "right" : "left");
                }
                break;
        }
        int a = e.getActionMasked();
        down = a != MotionEvent.ACTION_UP && a != MotionEvent.ACTION_CANCEL;
        invalidate();
        return true;
    }
}
