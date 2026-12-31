package com.varina.cinecoche;

import android.annotation.SuppressLint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

/** Capa invisible que se come todos los toques. Un candado discreto, mantenido 2 s, pide el PIN. */
@SuppressLint("ViewConstructor")
class LockView extends FrameLayout {
    private MainActivity a;
    private ImageView pad;
    private LinearLayout ask;
    private int fails;

    @SuppressLint("ClickableViewAccessibility")
    LockView(MainActivity act) {
        super(act);
        a = act;
        setVisibility(GONE);
        pad = new ImageView(a);
        pad.setImageResource(R.drawable.ic_lock);
        pad.setPadding(a.dp(18), a.dp(18), a.dp(18), a.dp(18));
        pad.setBackground(a.round(0x99000000, 32));
        pad.setAlpha(0f);
        LayoutParams p = new LayoutParams(a.dp(64), a.dp(64), Gravity.TOP | Gravity.END);
        p.setMargins(0, a.dp(24), a.dp(24), 0);
        addView(pad, p);
        pad.setOnTouchListener((v, e) -> {
            hint();
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { postDelayed(open, 2000); pad.animate().scaleX(1.35f).scaleY(1.35f).setDuration(2000); }
            else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL
                || e.getX() < 0 || e.getY() < 0 || e.getX() > v.getWidth() || e.getY() > v.getHeight()) { removeCallbacks(open); pad.animate().scaleX(1f).scaleY(1f).setDuration(150); }
            return true;
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && ask == null) hint();
        return true;
    }

    @Override public boolean dispatchTouchEvent(MotionEvent e) {
        if (ask != null && e.getActionMasked() == MotionEvent.ACTION_DOWN) { removeCallbacks(close); postDelayed(close, 15000); }
        return super.dispatchTouchEvent(e);
    }

    private final Runnable fade = () -> padAlpha(0f);
    private void padAlpha(float f) { pad.animate().alpha(f).setDuration(250); }
    private void hint() { removeCallbacks(fade); padAlpha(0.7f); postDelayed(fade, 2500); }

    void set(boolean on) {
        close.run();
        removeCallbacks(open);
        setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) hint();
    }

    private final Runnable close = () -> { if (ask != null) { removeView(ask); ask = null; } };

    private final Runnable open = () -> {
        if (ask != null) return;
        fails = 0;
        ask = new LinearLayout(a);
        ask.setOrientation(LinearLayout.VERTICAL);
        ask.setGravity(Gravity.CENTER_HORIZONTAL);
        ask.setPadding(a.dp(28), a.dp(20), a.dp(28), a.dp(20));
        ask.setBackground(a.round(0xF0161B21, 28));
        ask.setClickable(true);
        ask.addView(a.text("PIN para desbloquear", 18, MainActivity.FG), new LinearLayout.LayoutParams(-2, -2));
        ask.addView(new PinPad(a, p -> {
            if (p.equals(App.core.prefs.getString("pin", ""))) { a.unlockHere(); return true; }
            if (++fails >= 3) this.close.run();
            else ask.animate().translationX(a.dp(16)).setDuration(60).withEndAction(() -> { if (ask != null) ask.animate().translationX(0).setDuration(60); });
            return false;
        }), new LinearLayout.LayoutParams(-2, -2));
        addView(ask, new LayoutParams(-2, -2, Gravity.CENTER));
        removeCallbacks(this.close);
        postDelayed(this.close, 20000);   // si nadie termina el PIN, vuelve la película limpia
    };
}
