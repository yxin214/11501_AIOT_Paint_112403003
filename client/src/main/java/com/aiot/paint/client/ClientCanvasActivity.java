package com.aiot.paint.client;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.chip.Chip;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

/**
 * Client 第二頁：共享畫布。
 * <ul>
 *   <li>用手指自由繪畫，顏色為 Server 分配的顏色；頂部以色塊 +「Hi! 名稱」顯示。</li>
 *   <li>即時同步：DOWN 送 STROKE_START、MOVE 累積點每 30ms 批次送 STROKE_POINTS、UP 送 STROKE_END。</li>
 *   <li>工具列（只作用在自己的筆跡）：畫筆 / 橡皮擦切換、撤銷、清除我的筆跡（要確認）。
 *       這些操作都只送請求，等 Server 廣播回來才真正從畫面移除。</li>
 *   <li>通知區顯示最近 3 則通知（加入、離開、踢出、清除）。</li>
 *   <li>離開 / 返回鍵：送 LEAVE → 關閉 socket → 回到第一頁。
 *       被踢 / Server 關閉 / 斷線：自動回到第一頁，由第一頁以對話框告知原因。</li>
 * </ul>
 */
public class ClientCanvasActivity extends AppCompatActivity
        implements PaintConnection.Listener, PaintCanvasView.DrawListener, CanvasModel.Observer {

    private static final String TAG = "PaintClient";

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 繪畫中累積、尚未送出的點（"x,y;x,y"） */
    private final StringBuilder batch = new StringBuilder();
    private final Runnable flushRunnable = this::flushBatch;
    private String batchStrokeId;
    private boolean flushScheduled = false;

    private PaintConnection conn;
    private CanvasModel model;
    private PaintCanvasView canvasView;
    private MaterialButton btnUndo;
    private MaterialButton btnClearMine;
    private TextView tvModeHint;
    private Chip chipOnline;
    private NoticeBar noticeBar;
    private BottomSheetDialog membersSheet;
    private boolean leaving = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        conn = PaintConnection.getInstance(this);
        if (!conn.isConnected()) { // 例如程序被回收後重建：沒有連線就回第一頁
            finish();
            return;
        }
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_client_canvas);
        UiUtils.applyInsets(findViewById(R.id.root), false);
        model = conn.getModel();

        bindViews();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                leave();
            }
        });

        conn.attach(this);
        model.addObserver(this);
        onUsersChanged(conn.getUsers());
        noticeBar.setAll(conn.getNotices());
        updateToolButtons();
    }

    /** 綁定畫面元件與事件 */
    private void bindViews() {
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(conn.getServerName().isEmpty() ? getString(R.string.app_name) : conn.getServerName());
        toolbar.setSubtitle(getString(R.string.subtitle_address, conn.getHost(), conn.getPort()));
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.action_leave) {
                leave();
                return true;
            } else if (item.getItemId() == R.id.action_members) {
                showMembers();
                return true;
            }
            return false;
        });

        // 自己的顏色 + Hi! 名稱
        UiUtils.tintDot(findViewById(R.id.myColorDot), conn.getMyColor());
        ((TextView) findViewById(R.id.tvHello)).setText(getString(R.string.hello_name, conn.getMyName()));
        chipOnline = findViewById(R.id.chipOnline);
        chipOnline.setOnClickListener(v -> showMembers());

        noticeBar = new NoticeBar(findViewById(R.id.noticeList), findViewById(R.id.tvNoticeEmpty), conn.getMyName());

        canvasView = findViewById(R.id.canvasView);
        canvasView.setModel(model);
        canvasView.setOwner(conn.getMyUserId(), conn.getMyColor());
        canvasView.setDrawListener(this);
        canvasView.setDrawingEnabled(true);
        canvasView.setEmptyHint(getString(R.string.canvas_hint_client));
        tvModeHint = findViewById(R.id.tvModeHint);

        MaterialButtonToggleGroup toggle = findViewById(R.id.toggleMode);
        toggle.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) return;
            boolean eraser = checkedId == R.id.btnEraser;
            canvasView.setMode(eraser ? PaintCanvasView.Mode.ERASER : PaintCanvasView.Mode.PEN);
            tvModeHint.setVisibility(eraser ? View.VISIBLE : View.GONE);
            if (eraser) UiUtils.fadeIn(tvModeHint);
        });

        btnUndo = findViewById(R.id.btnUndo);
        btnClearMine = findViewById(R.id.btnClearMine);
        btnUndo.setOnClickListener(v -> {
            Log.d(TAG, "UNDO");
            conn.sendUndo(); // 等 Server 廣播 REMOVE_STROKE 才真正移除
        });
        btnClearMine.setOnClickListener(v -> confirmClearMine());
    }

    // ================== 工具列 ==================

    /** 清除自己的所有筆跡前先確認 */
    private void confirmClearMine() {
        new MaterialAlertDialogBuilder(this)
                .setIcon(R.drawable.ic_delete_sweep)
                .setTitle(R.string.dialog_clear_mine_title)
                .setMessage(R.string.dialog_clear_mine_msg)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_clear, (d, w) -> {
                    Log.d(TAG, "CLEAR_MINE");
                    conn.sendClearMine();
                })
                .show();
    }

    /** 沒有自己的筆跡時停用撤銷與清除 */
    private void updateToolButtons() {
        boolean hasMine = model.countByOwner(conn.getMyUserId()) > 0;
        btnUndo.setEnabled(hasMine);
        btnClearMine.setEnabled(hasMine);
    }

    @Override
    public void onCanvasChanged() {
        updateToolButtons();
    }

    // ================== PaintCanvasView.DrawListener：本機繪畫 → 協定 ==================

    @Override
    public String nextStrokeId() {
        return conn.nextStrokeId();
    }

    /** ACTION_DOWN：立刻送出 STROKE_START（含第一個點） */
    @Override
    public void onStrokeStarted(String id, float x, float y) {
        flushBatch();
        batchStrokeId = id;
        conn.sendStrokeStart(id, x, y);
    }

    /** ACTION_MOVE：累積點，每 30ms 批次送出一次 */
    @Override
    public void onStrokePoint(String id, float x, float y) {
        if (!id.equals(batchStrokeId)) {
            flushBatch();
            batchStrokeId = id;
        }
        Protocol.appendPoint(batch, x, y);
        if (!flushScheduled) {
            flushScheduled = true;
            handler.postDelayed(flushRunnable, Protocol.BATCH_INTERVAL_MS);
        }
    }

    /** ACTION_UP：先送出剩下的點，再送 STROKE_END */
    @Override
    public void onStrokeFinished(String id) {
        flushBatch();
        conn.sendStrokeEnd(id);
        batchStrokeId = null;
    }

    /** 畫到一半這筆被 Server 移除（例如剛好被清除）：丟掉未送的點，並請 Server 也刪除（若它已收到） */
    @Override
    public void onStrokeAborted(String id) {
        Log.d(TAG, "stroke aborted: " + id);
        if (id.equals(batchStrokeId)) {
            handler.removeCallbacks(flushRunnable);
            flushScheduled = false;
            batch.setLength(0);
            batchStrokeId = null;
        }
        conn.sendDeleteStroke(id);
    }

    /** 橡皮擦命中自己的筆跡：送 DELETE_STROKE，等 Server 廣播才移除 */
    @Override
    public void onEraseStroke(String id) {
        Log.d(TAG, "erase " + id);
        conn.sendDeleteStroke(id);
    }

    /** 把累積的點送出（STROKE_POINTS） */
    private void flushBatch() {
        handler.removeCallbacks(flushRunnable);
        flushScheduled = false;
        if (batch.length() > 0 && batchStrokeId != null) {
            conn.sendStrokePoints(batchStrokeId, batch.toString());
        }
        batch.setLength(0);
    }

    // ================== PaintConnection.Listener（UI 執行緒） ==================

    @Override
    public void onUsersChanged(List<UserInfo> users) {
        chipOnline.setText(getString(R.string.chip_online, users.size()));
        if (membersSheet != null && membersSheet.isShowing()) fillMembers(membersSheet, users);
    }

    @Override
    public void onNotice(PaintConnection.Notice notice) {
        noticeBar.add(notice);
    }

    /** 被踢 / Server 關閉 / 斷線：安全斷線後自動回到第一頁（第一頁會顯示原因） */
    @Override
    public void onSessionEnded(PaintConnection.EndReason reason) {
        Log.d(TAG, "session ended (" + reason + "), back to setup");
        leaving = true;
        finish();
    }

    // ================== 在線名單 ==================

    /** 以 BottomSheet 顯示在線名單（色塊、名稱、IP:Port） */
    private void showMembers() {
        if (membersSheet == null) {
            membersSheet = new BottomSheetDialog(this);
            membersSheet.setContentView(R.layout.bottom_sheet_members);
        }
        fillMembers(membersSheet, conn.getUsers());
        membersSheet.show();
    }

    private void fillMembers(BottomSheetDialog sheet, List<UserInfo> users) {
        TextView title = sheet.findViewById(R.id.tvSheetTitle);
        LinearLayout list = sheet.findViewById(R.id.userList);
        if (title == null || list == null) return;
        title.setText(getString(R.string.sheet_members_title, users.size()));
        list.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        for (UserInfo u : users) {
            View row = inflater.inflate(R.layout.item_member, list, false);
            UiUtils.tintDot(row.findViewById(R.id.colorDot), u.color);
            boolean me = u.userId.equals(conn.getMyUserId());
            ((TextView) row.findViewById(R.id.tvUserName)).setText(
                    me ? getString(R.string.member_me, u.name) : u.name);
            ((TextView) row.findViewById(R.id.tvUserDetail)).setText(u.address);
            list.addView(row);
        }
    }

    // ================== 離開 ==================

    /** 離開按鈕 / 返回鍵：送 LEAVE → 關閉 socket → 回到第一頁 */
    private void leave() {
        if (leaving) return;
        leaving = true;
        Log.d(TAG, "LEAVE pressed");
        flushBatch();
        conn.leave();
        finish();
    }

    @Override
    protected void onDestroy() {
        // 畫到一半頁面被重建（例如切換深色模式）：送出剩下的點並結束這一筆
        if (conn != null && conn.isConnected() && batchStrokeId != null) {
            flushBatch();
            conn.sendStrokeEnd(batchStrokeId);
            batchStrokeId = null;
        }
        handler.removeCallbacksAndMessages(null);
        if (conn != null) conn.detach(this);
        if (model != null) model.removeObserver(this);
        if (canvasView != null) {
            canvasView.setDrawListener(null);
            canvasView.setModel(null);
        }
        if (membersSheet != null) membersSheet.dismiss();
        // 頁面真的結束（不是被系統暫時回收）卻還沒離開時，確保連線被關閉
        if (isFinishing() && !leaving && conn != null) conn.leave();
        super.onDestroy();
    }
}
