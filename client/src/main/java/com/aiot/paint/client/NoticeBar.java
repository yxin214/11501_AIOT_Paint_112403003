package com.aiot.paint.client;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.ColorRes;
import androidx.core.content.ContextCompat;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 畫布頁頂部的固定通知區：以小膠囊顯示最近 3 則通知（新的在最上面，帶淡入動畫），
 * 例如「Alice 加入了」「Bob 被踢出」「Server 清除了畫布」。沒有通知時顯示提示文字。
 */
final class NoticeBar {

    /** 畫面上最多顯示幾則 */
    static final int MAX_VISIBLE = 3;

    private final Context context;
    private final LinearLayout container;
    private final View emptyView;
    private final String myName;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm", Locale.getDefault());

    NoticeBar(LinearLayout container, View emptyView, String myName) {
        this.context = container.getContext();
        this.container = container;
        this.emptyView = emptyView;
        this.myName = myName;
    }

    /** 還原既有通知（不播動畫）；list 為新的在前 */
    void setAll(List<PaintConnection.Notice> list) {
        container.removeAllViews();
        for (int i = 0; i < list.size() && i < MAX_VISIBLE; i++) {
            container.addView(makePill(list.get(i)));
        }
        updateEmpty();
    }

    /** 新增一則通知到最上面，超過 3 則就移除最舊的 */
    void add(PaintConnection.Notice n) {
        View pill = makePill(n);
        container.addView(pill, 0);
        while (container.getChildCount() > MAX_VISIBLE) {
            container.removeViewAt(container.getChildCount() - 1);
        }
        UiUtils.fadeIn(pill);
        updateEmpty();
    }

    private void updateEmpty() {
        emptyView.setVisibility(container.getChildCount() == 0 ? View.VISIBLE : View.GONE);
    }

    /** 建立一個通知膠囊：彩色圓點 + 文字 + 時間 */
    private View makePill(PaintConnection.Notice n) {
        View pill = LayoutInflater.from(context).inflate(R.layout.item_notice, container, false);
        UiUtils.tintDot(pill.findViewById(R.id.noticeDot), ContextCompat.getColor(context, colorOf(n.kind)));
        ((TextView) pill.findViewById(R.id.tvNoticeText)).setText(textOf(n));
        ((TextView) pill.findViewById(R.id.tvNoticeTime)).setText(timeFormat.format(new Date(n.time)));
        return pill;
    }

    /** 依通知種類組出中文訊息 */
    String textOf(PaintConnection.Notice n) {
        switch (n.kind) {
            case Protocol.NOTICE_JOIN:
                return context.getString(R.string.notice_join, n.name);
            case Protocol.NOTICE_LEAVE:
                return context.getString(R.string.notice_leave, n.name);
            case Protocol.NOTICE_DISCONNECT:
                return context.getString(R.string.notice_disconnect, n.name);
            case Protocol.NOTICE_KICK:
                return context.getString(R.string.notice_kick, n.name);
            case Protocol.NOTICE_CLEAR_USER:
                return n.name.equals(myName)
                        ? context.getString(R.string.notice_clear_me)
                        : context.getString(R.string.notice_clear_user, n.name);
            case Protocol.NOTICE_CLEAR_ALL:
                return context.getString(R.string.notice_clear_all);
            default:
                return n.kind + " " + n.name;
        }
    }

    @ColorRes
    private static int colorOf(String kind) {
        switch (kind) {
            case Protocol.NOTICE_JOIN:
                return R.color.event_join;
            case Protocol.NOTICE_KICK:
                return R.color.event_kick;
            case Protocol.NOTICE_CLEAR_USER:
            case Protocol.NOTICE_CLEAR_ALL:
                return R.color.event_clear;
            default:
                return R.color.event_leave;
        }
    }
}
