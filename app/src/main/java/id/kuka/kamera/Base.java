package id.kuka.kamera;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;

/** Gaya yang dipakai bersama oleh layar kamera dan galeri. */
abstract class Base extends Activity {
    static final int INK = 0xFF11151C, CARD = 0xFF2A303A, DIM = 0xFFB8C0CC, RED = 0xFFFF6B6B;
    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    TextView label(String t, int sp, int color) { TextView v = new TextView(this); v.setText(t); v.setTextColor(color); v.setTextSize(sp); return v; }
    Drawable pill(int c, int r) { GradientDrawable g = new GradientDrawable(); g.setColor(c); g.setCornerRadius(dp(r)); return g; }
    Drawable focusable(int normal) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, pill(Color.WHITE, 10));
        d.addState(new int[]{android.R.attr.state_hovered}, pill(0xFF465063, 10));
        d.addState(new int[]{}, pill(normal, 10));
        return d;
    }
    static ColorStateList onFocus(int normal) { return new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}}, new int[]{INK, normal}); }
    /** Tombol yang berbagi lebar baris sama rata; last: tanpa jarak di kanan. */
    Button button(LinearLayout row, String text, boolean last, View.OnClickListener l) {
        Button b = new Button(this, null, 0);
        b.setText(text); b.setTextSize(14); b.setAllCaps(false); b.setGravity(Gravity.CENTER); b.setSingleLine(); b.setEllipsize(TextUtils.TruncateAt.END);
        b.setBackground(focusable(CARD)); b.setTextColor(onFocus(Color.WHITE));
        b.setFocusable(true); b.setClickable(true); b.setPadding(dp(6), 0, dp(6), 0);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(48), 1);
        p.setMarginEnd(last ? 0 : dp(8));
        row.addView(b, p);
        return b;
    }
}
