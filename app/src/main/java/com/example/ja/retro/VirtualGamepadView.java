package com.example.ja.retro;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import com.swordfish.libretrodroid.GLRetroView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * On-screen controller drawn on top of the game. Layout adapts to each system's button set
 * (from {@link Systems}). Multi-touch, slide-between-buttons and 8-way / analog stick.
 */
public final class VirtualGamepadView extends View {

    public interface Listener {
        void onKey(int action, int keyCode);
        void onMotion(int source, float x, float y);
        void onMenu();
    }

    private static final int SHAPE_CIRCLE = 0, SHAPE_RECT = 1;

    private static final class Control {
        String label;
        int keyCode;          // for buttons
        float cvx, cvy;       // for N64 C-buttons: right-stick direction
        boolean isC, isMenu;
        int shape;
        float x, y, r;        // circle
        RectF rect;           // rect
        boolean pressed;

        boolean hit(float px, float py, float slop) {
            if (shape == SHAPE_CIRCLE) {
                float dx = px - x, dy = py - y;
                return dx * dx + dy * dy <= (r + slop) * (r + slop);
            }
            return px >= rect.left - slop && px <= rect.right + slop && py >= rect.top - slop && py <= rect.bottom + slop;
        }
    }

    private final Systems.GameSystem sys;
    private final Listener listener;
    private final List<Control> controls = new ArrayList<>();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float padX, padY, padR;
    private int padPointer = -1;
    private float padVx, padVy;
    private float sentPadX, sentPadY;
    private float sentCx, sentCy;
    private float slop;

    public VirtualGamepadView(Context c, Systems.GameSystem sys, Listener listener) {
        super(c);
        this.sys = sys;
        this.listener = listener;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(3f);
        stroke.setColor(Color.argb(150, 255, 255, 255));
        text.setColor(Color.argb(210, 255, 255, 255));
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        setHapticFeedbackEnabled(true);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        layoutControls(w, h);
    }

    private Control circle(String label, int key, float x, float y, float r) {
        Control c = new Control();
        c.label = label;
        c.keyCode = key;
        c.shape = SHAPE_CIRCLE;
        c.x = x;
        c.y = y;
        c.r = r;
        controls.add(c);
        return c;
    }

    private Control rect(String label, int key, float l, float t, float r, float b) {
        Control c = new Control();
        c.label = label;
        c.keyCode = key;
        c.shape = SHAPE_RECT;
        c.rect = new RectF(l, t, r, b);
        controls.add(c);
        return c;
    }

    private void layoutControls(int w, int h) {
        controls.clear();
        boolean portrait = h > w;
        float s = Math.min(w, h);
        float br = s * 0.075f;
        padR = s * 0.18f;
        slop = br * 0.25f;
        float cy = portrait ? h - s * 0.33f : h - s * 0.27f;
        padX = padR + s * 0.08f;
        padY = cy;
        float fx = w - padR - s * 0.08f;
        text.setTextSize(br * 0.62f);

        // Face buttons
        List<Systems.Btn> face = sys.face;
        int n = face.size();
        float d = br * 2.15f;
        if (n == 1) {
            circle(face.get(0).label, face.get(0).keyCode, fx, cy, br * 1.3f);
        } else if (n == 2) {
            circle(face.get(0).label, face.get(0).keyCode, fx - d * 0.6f, cy + br * 0.6f, br);
            circle(face.get(1).label, face.get(1).keyCode, fx + d * 0.6f, cy - br * 0.6f, br);
        } else if (n == 3) {
            for (int i = 0; i < 3; i++)
                circle(face.get(i).label, face.get(i).keyCode, fx + (i - 1) * d, cy + (1 - i) * br * 0.5f, br);
        } else if (n == 4) {
            for (Systems.Btn b : face) {
                float x = fx, y = cy;
                if (b.keyCode == Systems.K_X) y -= d;
                else if (b.keyCode == Systems.K_B) y += d;
                else if (b.keyCode == Systems.K_Y) x -= d;
                else x += d;
                circle(b.label, b.keyCode, x, y, br);
            }
        } else {
            for (int i = 0; i < n; i++) {
                int row = i / 3, col = i % 3;
                circle(face.get(i).label, face.get(i).keyCode, fx + (col - 1) * d, cy + (row == 0 ? -br * 1.15f : br * 1.15f), br * 0.92f);
            }
        }

        // N64 C-buttons (right analog stick) above the face buttons
        if (sys.cButtons) {
            float ccx = fx, ccy = cy - d - br * 2.6f, cr = br * 0.6f, cd = cr * 1.9f;
            float[][] dirs = {{0, -1}, {0, 1}, {-1, 0}, {1, 0}};
            String[] lbl = {"C▲", "C▼", "C◀", "C▶"};
            for (int i = 0; i < 4; i++) {
                Control c = circle(lbl[i], 0, ccx + dirs[i][0] * cd, ccy + dirs[i][1] * cd, cr);
                c.isC = true;
                c.cvx = dirs[i][0];
                c.cvy = dirs[i][1];
            }
        }

        // Shoulders: L* on the left, R* on the right, stacked
        float sw = s * 0.22f, sh = s * 0.085f, top = portrait ? cy - padR - s * 0.36f : s * 0.04f;
        int li = 0, ri = 0;
        for (Systems.Btn b : sys.shoulders) {
            boolean right = b.keyCode == Systems.K_R || b.keyCode == Systems.K_R2;
            int idx = right ? ri++ : li++;
            float t = top + idx * (sh + s * 0.02f);
            if (right) rect(b.label, b.keyCode, w - s * 0.04f - sw, t, w - s * 0.04f, t + sh);
            else rect(b.label, b.keyCode, s * 0.04f, t, s * 0.04f + sw, t + sh);
        }

        // Select / Start
        float bw = s * 0.17f, bh = s * 0.075f, by = h - s * 0.1f;
        if (sys.selectLabel != null) rect(sys.selectLabel, KeyEvent.KEYCODE_BUTTON_SELECT, w / 2f - bw - s * 0.03f, by, w / 2f - s * 0.03f, by + bh);
        if (sys.startLabel != null) rect(sys.startLabel, KeyEvent.KEYCODE_BUTTON_START, w / 2f + s * 0.03f, by, w / 2f + bw + s * 0.03f, by + bh);

        // Menu
        Control m = rect("≡ Menu", 0, w / 2f - s * 0.09f, s * 0.02f, w / 2f + s * 0.09f, s * 0.02f + bh);
        m.isMenu = true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        // D-pad / stick
        fill.setColor(Color.argb(60, 255, 255, 255));
        canvas.drawCircle(padX, padY, padR, fill);
        canvas.drawCircle(padX, padY, padR, stroke);
        if (sys.analogStick) {
            fill.setColor(Color.argb(140, 255, 255, 255));
            canvas.drawCircle(padX + padVx * padR * 0.6f, padY + padVy * padR * 0.6f, padR * 0.4f, fill);
        } else {
            float a = padR * 0.55f;
            text.setTextSize(padR * 0.32f);
            canvas.drawText("▲", padX, padY - a + padR * 0.1f, text);
            canvas.drawText("▼", padX, padY + a + padR * 0.1f, text);
            canvas.drawText("◀", padX - a, padY + padR * 0.1f, text);
            canvas.drawText("▶", padX + a, padY + padR * 0.1f, text);
            if (padVx != 0 || padVy != 0) {
                fill.setColor(Color.argb(120, 255, 255, 255));
                canvas.drawCircle(padX + padVx * a, padY + padVy * a, padR * 0.25f, fill);
            }
        }
        for (Control c : controls) {
            fill.setColor(c.pressed ? Color.argb(170, 255, 255, 255) : Color.argb(60, 255, 255, 255));
            float ts;
            if (c.shape == SHAPE_CIRCLE) {
                canvas.drawCircle(c.x, c.y, c.r, fill);
                canvas.drawCircle(c.x, c.y, c.r, stroke);
                ts = c.r * (c.label.length() > 2 ? 0.5f : 0.75f);
                text.setTextSize(ts);
                canvas.drawText(c.label, c.x, c.y + ts * 0.35f, text);
            } else {
                float rr = c.rect.height() / 2f;
                canvas.drawRoundRect(c.rect, rr, rr, fill);
                canvas.drawRoundRect(c.rect, rr, rr, stroke);
                ts = c.rect.height() * 0.45f;
                text.setTextSize(ts);
                canvas.drawText(c.label, c.rect.centerX(), c.rect.centerY() + ts * 0.35f, text);
            }
        }
    }

    private boolean onPad(float x, float y) {
        float dx = x - padX, dy = y - padY;
        return dx * dx + dy * dy <= padR * padR * 1.3f;
    }

    private Control controlAt(float x, float y) {
        for (Control c : controls) if (c.hit(x, y, slop)) return c;
        return null;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        int upIndex = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) ? e.getActionIndex() : -1;

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            int i = e.getActionIndex();
            float x = e.getX(i), y = e.getY(i);
            Control c = controlAt(x, y);
            if (c != null && c.isMenu) {
                listener.onMenu();
                return true;
            }
            if (c == null && onPad(x, y)) {
                padPointer = e.getPointerId(i);
            } else if (c == null && action == MotionEvent.ACTION_DOWN && sys.touchScreen) {
                return false; // let the touch reach the game (DS touch screen)
            }
        }

        Set<Control> now = new HashSet<>();
        float vx = 0, vy = 0;
        boolean padActive = false;
        if (action != MotionEvent.ACTION_CANCEL) {
            for (int i = 0; i < e.getPointerCount(); i++) {
                if (i == upIndex) continue;
                float x = e.getX(i), y = e.getY(i);
                if (e.getPointerId(i) == padPointer) {
                    padActive = true;
                    float dx = (x - padX) / padR, dy = (y - padY) / padR;
                    float len = (float) Math.sqrt(dx * dx + dy * dy);
                    if (len > 1f) { dx /= len; dy /= len; len = 1f; }
                    if (sys.analogStick) {
                        vx = dx; vy = dy;
                    } else if (len > 0.25f) {
                        double ang = Math.atan2(dy, dx);
                        int oct = (int) Math.round(ang / (Math.PI / 4)) & 7;
                        int[][] dirs = {{1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}, {0, -1}, {1, -1}};
                        vx = dirs[oct][0];
                        vy = dirs[oct][1];
                    }
                    continue;
                }
                Control c = controlAt(x, y);
                if (c != null && !c.isMenu) now.add(c);
            }
        }
        if (!padActive) padPointer = -1;

        boolean changed = false;
        float cx = 0, cy = 0;
        for (Control c : controls) {
            boolean p = now.contains(c);
            if (c.isC && p) { cx += c.cvx; cy += c.cvy; }
            if (p == c.pressed) continue;
            c.pressed = p;
            changed = true;
            if (c.isC) continue;
            listener.onKey(p ? KeyEvent.ACTION_DOWN : KeyEvent.ACTION_UP, c.keyCode);
            if (p) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
        if (cx != sentCx || cy != sentCy) {
            sentCx = cx;
            sentCy = cy;
            listener.onMotion(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, Math.max(-1, Math.min(1, cx)), Math.max(-1, Math.min(1, cy)));
        }
        if (vx != sentPadX || vy != sentPadY) {
            if (!sys.analogStick && (vx != 0 || vy != 0)) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            sentPadX = vx;
            sentPadY = vy;
            listener.onMotion(sys.analogStick ? GLRetroView.MOTION_SOURCE_ANALOG_LEFT : GLRetroView.MOTION_SOURCE_DPAD, vx, vy);
            changed = true;
        }
        padVx = vx;
        padVy = vy;
        if (changed) invalidate();
        return true;
    }
}
