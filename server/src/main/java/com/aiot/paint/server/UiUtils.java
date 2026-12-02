package com.aiot.paint.server;

import android.content.res.ColorStateList;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/**
 * UI 小工具：edge-to-edge 的系統列 / 鍵盤 insets、圓形色塊上色、淡入動畫。
 */
public final class UiUtils {

    private UiUtils() {
    }

    /**
     * 讓 root 依系統列（與鍵盤）高度加 padding，內容不會被狀態列 / 導覽列 / 鍵盤遮住。
     *
     * @param includeIme 第一頁有輸入框時為 true：底部 padding 取導覽列與鍵盤的較大者
     */
    public static void applyInsets(View root, boolean includeIme) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            int bottom = bars.bottom;
            if (includeIme) bottom = Math.max(bottom, insets.getInsets(WindowInsetsCompat.Type.ime()).bottom);
            v.setPadding(bars.left, bars.top, bars.right, bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    /** 把圓形色塊（背景為 bg_color_dot）染成指定顏色 */
    public static void tintDot(View dot, int color) {
        dot.setBackgroundTintList(ColorStateList.valueOf(color));
    }

    /** 新加入的項目淡入 */
    public static void fadeIn(View v) {
        v.startAnimation(AnimationUtils.loadAnimation(v.getContext(), R.anim.fade_slide_in));
    }
}
