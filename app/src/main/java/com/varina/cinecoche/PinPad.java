package com.varina.cinecoche;

import android.content.res.ColorStateList;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Teclado de 4 cifras. */
class PinPad extends LinearLayout {
    interface Done { boolean ok(String pin); }
    private final StringBuilder in = new StringBuilder();
    private final TextView dots;

    PinPad(MainActivity a, Done done) {
        super(a);
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        dots = a.text("○ ○ ○ ○", 26, MainActivity.ACC);
        dots.setPadding(0, 0, 0, a.dp(12));
        addView(dots, new LayoutParams(-2, -2));
        GridLayout g = new GridLayout(a);
        g.setColumnCount(3);
        for (String k : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫"}) {
            TextView t = a.text(k, 26, MainActivity.FG);
            t.setGravity(Gravity.CENTER);
            GridLayout.LayoutParams p = new GridLayout.LayoutParams();
            p.width = a.dp(88); p.height = a.dp(60);
            p.setMargins(a.dp(6), a.dp(6), a.dp(6), a.dp(6));
            if (!k.isEmpty()) {
                t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), a.round(0xFF2B333C, 18), null));
                t.setOnClickListener(v -> {
                    if (k.equals("⌫")) { if (in.length() > 0) in.setLength(in.length() - 1); }
                    else if (in.length() < 4) in.append(k);
                    draw();
                    if (in.length() == 4) { String s = in.toString(); in.setLength(0); postDelayed(() -> { draw(); done.ok(s); }, 120); }
                });
            }
            g.addView(t, p);
        }
        addView(g, new LayoutParams(-2, -2));
    }

    private void draw() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 4; i++) b.append(i < in.length() ? "●" : "○").append(i < 3 ? " " : "");
        dots.setText(b);
    }
}
