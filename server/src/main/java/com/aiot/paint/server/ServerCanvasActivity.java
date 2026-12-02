package com.aiot.paint.server;

import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.ColorRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.chip.Chip;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Server 第二頁：啟動 ServerSocket(6200)，即時顯示所有使用者的筆跡（Server 只能觀看、不能畫），
 * 並提供使用者管理（清除某人筆跡 / 踢出）、清除所有筆跡、事件紀錄與 STOP SERVER。
 * <p>
 * PaintServer 的 callback 都在背景執行緒，這裡一律用 Handler.post 交給 UI 執行緒，
 * 筆跡資料（CanvasModel）只在 UI 執行緒修改；用 post 而不是 runOnUiThread，確保事件依抵達順序處理。
 * STOP / 返回鍵：PaintServer 先廣播 SERVER_CLOSE、再關閉所有 socket，然後回到第一頁。
 */
public class ServerCanvasActivity extends AppCompatActivity
        implements PaintServer.Listener, UsersSheet.Actions {

    private static final String TAG = "PaintServer";
    public static final String EXTRA_SERVER_NAME = "server_name";
    /** 事件紀錄最多保留幾筆 */
    private static final int MAX_LOG_ENTRIES = 100;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CanvasModel model = new CanvasModel();
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private PaintServer server;
    private String serverName;
    private boolean running = false;
    private boolean leaving = false;
    private int logCount = 0;
    private boolean logExpanded = false;
    /** 事件紀錄資料（最新在前）；深色模式切換重建畫面時用來重新顯示 */
    private final List<LogEntry> logEntries = new ArrayList<>();
    /** 目前狀態文字與 toolbar 副標題（重建畫面時還原） */
    private String statusText;
    private String addressSubtitle;
    /** 目前的深色 / 淺色模式，用來判斷是否需要重建畫面 */
    private int nightMode;

    /** 一筆事件紀錄 */
    private static final class LogEntry {
        final PaintServer.EventType type;
        final String text;
        final String time;

        LogEntry(PaintServer.EventType type, String text, String time) {
            this.type = type;
            this.text = text;
            this.time = time;
        }
    }

    private MaterialToolbar toolbar;
    private PaintCanvasView canvasView;
    private Chip chipOnline;
    private TextView tvStatus;
    private View statusDot;
    private TextView tvLogLatest;
    private TextView tvLogCount;
    private ImageView ivLogExpand;
    private ScrollView logScroll;
    private LinearLayout logList;
    private UsersSheet usersSheet;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_server_canvas);
        UiUtils.applyInsets(findViewById(R.id.root), false);

        serverName = getIntent().getStringExtra(EXTRA_SERVER_NAME);
        if (serverName == null || serverName.trim().isEmpty()) serverName = getString(R.string.default_server_name);

        nightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        bindViews();
        setRunning(false, getString(R.string.status_starting));
        updateOnlineChip(0);

        // 返回鍵與 STOP SERVER 走同一個流程
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                stopAndLeave();
            }
        });

        // 啟動 Server（ServerSocket 在背景執行緒建立）
        server = new PaintServer(this, serverName, Protocol.DEFAULT_PORT);
        server.setListener(this);
        server.start();
    }

    /** 綁定畫面元件與事件 */
    private void bindViews() {
        toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(serverName);
        if (addressSubtitle != null) toolbar.setSubtitle(addressSubtitle);
        else toolbar.setSubtitle(R.string.subtitle_watch_only);
        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_users) {
                showUsers();
                return true;
            } else if (id == R.id.action_clear_all) {
                confirmClearAll();
                return true;
            }
            return false;
        });

        canvasView = findViewById(R.id.canvasView);
        canvasView.setModel(model);
        canvasView.setDrawingEnabled(false); // Server 只負責觀看與管理
        canvasView.setEmptyHint(getString(R.string.canvas_hint_server));

        chipOnline = findViewById(R.id.chipOnline);
        tvStatus = findViewById(R.id.tvStatus);
        statusDot = findViewById(R.id.statusDot);
        chipOnline.setOnClickListener(v -> showUsers());
        findViewById(R.id.btnStop).setOnClickListener(v -> stopAndLeave());

        tvLogLatest = findViewById(R.id.tvLogLatest);
        tvLogCount = findViewById(R.id.tvLogCount);
        ivLogExpand = findViewById(R.id.ivLogExpand);
        logScroll = findViewById(R.id.logScroll);
        logList = findViewById(R.id.logList);
        findViewById(R.id.logHeader).setOnClickListener(v -> toggleLog());
    }

    // ================== PaintServer.Listener（背景執行緒 → post 到 UI 執行緒） ==================

    @Override
    public void onServerStarted(String ip, int port) {
        onUi(() -> {
            setRunning(true, getString(R.string.status_live));
            addressSubtitle = getString(R.string.subtitle_running, ip, port);
            toolbar.setSubtitle(addressSubtitle); // 頂部顯示 Server IP:Port
        });
    }

    @Override
    public void onServerError(String reason) {
        onUi(() -> {
            setRunning(false, getString(R.string.status_failed));
            Snackbar.make(canvasView, getString(R.string.msg_server_start_failed, reason),
                    Snackbar.LENGTH_LONG).show();
        });
    }

    @Override
    public void onUsersChanged() {
        onUi(() -> {
            updateOnlineChip(server.getOnlineCount());
            refreshUsersSheet();
        });
    }

    @Override
    public void onEvent(PaintServer.EventType type, String text) {
        onUi(() -> addLog(type, text));
    }

    @Override
    public void onStrokeStarted(String id, String ownerId, int color, float[] points) {
        onUi(() -> {
            model.startStroke(id, ownerId, color, points);
            refreshUsersSheet();
        });
    }

    @Override
    public void onStrokePoints(String id, float[] points) {
        onUi(() -> model.appendPoints(id, points));
    }

    @Override
    public void onStrokeEnded(String id) {
        onUi(() -> model.endStroke(id));
    }

    @Override
    public void onStrokeRemoved(String id) {
        onUi(() -> {
            model.removeStroke(id);
            refreshUsersSheet();
        });
    }

    @Override
    public void onUserStrokesCleared(String userId) {
        onUi(() -> {
            model.removeOwner(userId);
            refreshUsersSheet();
        });
    }

    @Override
    public void onAllStrokesCleared() {
        onUi(() -> {
            model.clear();
            refreshUsersSheet();
        });
    }

    // ================== 使用者管理 ==================

    /** 開啟使用者列表 BottomSheet */
    private void showUsers() {
        if (usersSheet == null) usersSheet = new UsersSheet(this, this);
        usersSheet.show(server.getUsers(), model);
    }

    /** 名單或筆跡數變動時，若列表開著就刷新 */
    private void refreshUsersSheet() {
        if (usersSheet != null && usersSheet.isShowing()) usersSheet.update(server.getUsers(), model);
    }

    /** 清除指定使用者的筆跡（只是排入佇列，不在主執行緒做 I/O） */
    @Override
    public void onClearUser(UserInfo user) {
        Log.d(TAG, "UI: clear strokes of " + user.name);
        server.clearUserStrokes(user.userId);
    }

    /** 踢出前先確認 */
    @Override
    public void onKickUser(UserInfo user) {
        new MaterialAlertDialogBuilder(this)
                .setIcon(R.drawable.ic_person_remove)
                .setTitle(R.string.dialog_kick_title)
                .setMessage(getString(R.string.dialog_kick_msg, user.name))
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_kick, (d, w) -> {
                    Log.d(TAG, "UI: kick " + user.name);
                    server.kick(user.userId);
                })
                .show();
    }

    /** 清除所有筆跡前先確認 */
    private void confirmClearAll() {
        if (!running) return;
        new MaterialAlertDialogBuilder(this)
                .setIcon(R.drawable.ic_delete_sweep)
                .setTitle(R.string.dialog_clear_all_title)
                .setMessage(R.string.dialog_clear_all_msg)
                .setNegativeButton(R.string.btn_cancel, null)
                .setPositiveButton(R.string.btn_clear, (d, w) -> {
                    server.clearAll();
                    Snackbar.make(canvasView, R.string.msg_cleared_all, Snackbar.LENGTH_SHORT).show();
                })
                .show();
    }

    // ================== 事件紀錄 ==================

    /** 新增一筆事件紀錄（最新的在最上面），標題列顯示最新一筆 */
    private void addLog(PaintServer.EventType type, String text) {
        LogEntry entry = new LogEntry(type, text, timeFormat.format(new Date()));
        logEntries.add(0, entry);
        if (logEntries.size() > MAX_LOG_ENTRIES) logEntries.remove(logEntries.size() - 1);
        View row = inflateLogRow(entry);
        logList.addView(row, 0);
        if (logList.getChildCount() > MAX_LOG_ENTRIES) logList.removeViewAt(logList.getChildCount() - 1);
        if (logExpanded) {
            UiUtils.fadeIn(row);
            logScroll.scrollTo(0, 0);
        }
        logCount++;
        tvLogLatest.setText(text);
        UiUtils.fadeIn(tvLogLatest);
        tvLogCount.setText(String.valueOf(logCount));
        tvLogCount.setVisibility(View.VISIBLE);
    }

    /** 產生一列事件紀錄的畫面 */
    private View inflateLogRow(LogEntry entry) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_log, logList, false);
        UiUtils.tintDot(row.findViewById(R.id.logDot), ContextCompat.getColor(this, colorOf(entry.type)));
        ((TextView) row.findViewById(R.id.tvLogTime)).setText(entry.time);
        ((TextView) row.findViewById(R.id.tvLogText)).setText(entry.text);
        return row;
    }

    @ColorRes
    private static int colorOf(PaintServer.EventType type) {
        switch (type) {
            case JOIN:
                return R.color.event_join;
            case LEAVE:
                return R.color.event_leave;
            case KICK:
            case ERROR:
                return R.color.event_kick;
            case CLEAR:
                return R.color.event_clear;
            default:
                return R.color.event_info;
        }
    }

    /** 展開 / 收合事件紀錄 */
    private void toggleLog() {
        logExpanded = !logExpanded;
        logScroll.setVisibility(logExpanded ? View.VISIBLE : View.GONE);
        ivLogExpand.animate().rotation(logExpanded ? 0f : 180f).setDuration(200).start();
    }

    // ================== 深色模式切換 ==================

    /**
     * Manifest 宣告了 uiMode configChanges，切換深色模式時 Activity 不會重建（避免 Server 被關掉），
     * 所以這裡自己重新載入版面，並把狀態、IP、在線人數、事件紀錄還原。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int newNight = newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (newNight == nightMode) return;
        nightMode = newNight;
        Log.d(TAG, "night mode changed, rebuilding UI");
        rebuildUi();
    }

    /** 重新 inflate 版面並還原所有畫面狀態（資料都在欄位或 PaintServer 裡） */
    private void rebuildUi() {
        if (usersSheet != null) {
            usersSheet.dismiss();
            usersSheet = null;
        }
        canvasView.setModel(null);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_server_canvas);
        UiUtils.applyInsets(findViewById(R.id.root), false);
        bindViews();
        setRunning(running, statusText);
        updateOnlineChip(server != null ? server.getOnlineCount() : 0);

        // 還原事件紀錄
        for (LogEntry entry : logEntries) logList.addView(inflateLogRow(entry));
        if (!logEntries.isEmpty()) {
            tvLogLatest.setText(logEntries.get(0).text);
            tvLogCount.setText(String.valueOf(logCount));
            tvLogCount.setVisibility(View.VISIBLE);
        }
        logScroll.setVisibility(logExpanded ? View.VISIBLE : View.GONE);
        ivLogExpand.setRotation(logExpanded ? 0f : 180f);
    }

    // ================== 關閉 ==================

    /** STOP SERVER / 返回鍵：廣播 SERVER_CLOSE、關閉所有 socket，然後回到第一頁 */
    private void stopAndLeave() {
        if (leaving) return;
        leaving = true;
        Log.d(TAG, "STOP pressed, closing server");
        shutdownServer();
        finish();
    }

    /** 釋放 Server 資源（可重複呼叫；實際關閉在 PaintServer 的背景執行緒） */
    private void shutdownServer() {
        if (server != null) {
            server.setListener(null);
            server.stop();
        }
        running = false;
    }

    @Override
    protected void onDestroy() {
        // 不論是 STOP 或系統回收 Activity，都確保 ServerSocket 與所有連線被關閉
        shutdownServer();
        mainHandler.removeCallbacksAndMessages(null);
        if (usersSheet != null) usersSheet.dismiss();
        canvasView.setModel(null);
        super.onDestroy();
    }

    // ================== UI 輔助 ==================

    /** 依序交給 UI 執行緒處理；Activity 已結束時忽略 */
    private void onUi(Runnable r) {
        mainHandler.post(() -> {
            if (!isFinishing() && !isDestroyed()) r.run();
        });
    }

    private void setRunning(boolean value, String status) {
        running = value;
        statusText = status;
        tvStatus.setText(status);
        UiUtils.tintDot(statusDot, ContextCompat.getColor(this,
                value ? R.color.status_online : R.color.status_offline));
        toolbar.getMenu().findItem(R.id.action_clear_all).setEnabled(value);
    }

    private void updateOnlineChip(int count) {
        chipOnline.setText(getString(R.string.chip_online, count));
    }
}
