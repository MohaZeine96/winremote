package com.example.winremote;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.View;
import androidx.core.widget.TextViewCompat;
import com.google.android.material.button.MaterialButton;

final class Ui {
    static int dp(Context c, int v) { return Math.round(v * c.getResources().getDisplayMetrics().density); }

    static MaterialButton btn(Context c, String label, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(c);
        b.setText(label); b.setAllCaps(false); b.setTextSize(15);
        b.setMaxLines(1); b.setMinWidth(0); b.setPadding(dp(c, 4), 0, dp(c, 4), 0);
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(b, 9, 15, 1, TypedValue.COMPLEX_UNIT_SP);
        b.setCornerRadius(dp(c, 16)); b.setInsetTop(0); b.setInsetBottom(0); b.setMinimumHeight(dp(c, 48));
        b.setBackgroundTintList(ColorStateList.valueOf(0xFF1C2433));
        b.setTextColor(0xFFE8EDF5);
        b.setRippleColor(ColorStateList.valueOf(0x334CC2FF));
        if (l != null) b.setOnClickListener(l);
        return b;
    }
}
