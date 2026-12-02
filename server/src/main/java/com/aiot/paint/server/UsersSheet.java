package com.aiot.paint.server;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;

import java.util.List;

/**
 * Server 的使用者列表 BottomSheet：每一列顯示圓形色塊、名稱、IP:Port、筆跡數，以及「清除」「踢出」按鈕。
 * 開啟期間名單或筆跡有變動時，Activity 呼叫 {@link #update} 即時刷新。
 */
final class UsersSheet {

    /** 列上按鈕的動作（由 Activity 實作） */
    interface Actions {
        void onClearUser(UserInfo user);

        void onKickUser(UserInfo user);
    }

    private final Activity activity;
    private final Actions actions;
    private final BottomSheetDialog dialog;
    private final TextView tvTitle;
    private final LinearLayout list;
    private final View emptyView;

    UsersSheet(Activity activity, Actions actions) {
        this.activity = activity;
        this.actions = actions;
        dialog = new BottomSheetDialog(activity);
        View content = LayoutInflater.from(activity).inflate(R.layout.bottom_sheet_users, null, false);
        tvTitle = content.findViewById(R.id.tvSheetTitle);
        list = content.findViewById(R.id.userList);
        emptyView = content.findViewById(R.id.tvEmpty);
        dialog.setContentView(content);
    }

    void show(List<UserInfo> users, CanvasModel model) {
        update(users, model);
        dialog.show();
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    void dismiss() {
        dialog.dismiss();
    }

    /** 重建所有列（人數很少，直接重建最簡單也不會出錯） */
    void update(List<UserInfo> users, CanvasModel model) {
        tvTitle.setText(activity.getString(R.string.sheet_users_title, users.size()));
        emptyView.setVisibility(users.isEmpty() ? View.VISIBLE : View.GONE);
        list.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(activity);
        for (UserInfo u : users) {
            View row = inflater.inflate(R.layout.item_user, list, false);
            UiUtils.tintDot(row.findViewById(R.id.colorDot), u.color);
            ((TextView) row.findViewById(R.id.tvUserName)).setText(u.name);
            ((TextView) row.findViewById(R.id.tvUserDetail)).setText(
                    activity.getString(R.string.user_detail, u.address, model.countByOwner(u.userId)));
            MaterialButton btnClear = row.findViewById(R.id.btnClearUser);
            MaterialButton btnKick = row.findViewById(R.id.btnKickUser);
            btnClear.setContentDescription(activity.getString(R.string.cd_clear_user, u.name));
            btnKick.setContentDescription(activity.getString(R.string.cd_kick_user, u.name));
            btnClear.setOnClickListener(v -> actions.onClearUser(u));
            btnKick.setOnClickListener(v -> actions.onKickUser(u));
            list.addView(row);
        }
    }
}
