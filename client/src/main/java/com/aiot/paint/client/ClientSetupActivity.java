package com.aiot.paint.client;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.LinearProgressIndicator;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.regex.Pattern;

/**
 * Client 第一頁：輸入名稱、Server IP（預設 10.0.2.2）、Port（預設 6200），按 CONNECT 連線。
 * <ul>
 *   <li>欄位檢查不通過就在該欄顯示錯誤。</li>
 *   <li>連線在背景執行（timeout 5 秒），期間顯示 loading 並停用輸入。</li>
 *   <li>失敗用 Snackbar 顯示原因；名稱重複時顯示「名稱已被使用」。</li>
 *   <li>從畫布頁被踢出 / Server 關閉而回來時，用對話框告知原因。</li>
 * </ul>
 */
public class ClientSetupActivity extends AppCompatActivity {

    private static final String TAG = "PaintClient";
    /** IPv4 或主機名稱 */
    private static final Pattern HOST_PATTERN = Pattern.compile(
            "^(((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)"
                    + "|[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*)$");

    private TextInputLayout tilName;
    private TextInputLayout tilHost;
    private TextInputLayout tilPort;
    private TextInputEditText etName;
    private TextInputEditText etHost;
    private TextInputEditText etPort;
    private MaterialButton btnConnect;
    private LinearProgressIndicator progress;
    private boolean connecting = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_client_setup);
        UiUtils.applyInsets(findViewById(R.id.root), true);

        tilName = findViewById(R.id.tilName);
        tilHost = findViewById(R.id.tilHost);
        tilPort = findViewById(R.id.tilPort);
        etName = findViewById(R.id.etName);
        etHost = findViewById(R.id.etHost);
        etPort = findViewById(R.id.etPort);
        btnConnect = findViewById(R.id.btnConnect);
        progress = findViewById(R.id.progress);

        etPort.setText(String.valueOf(Protocol.DEFAULT_PORT));
        btnConnect.setOnClickListener(v -> attemptConnect());
        etPort.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                attemptConnect();
                return true;
            }
            return false;
        });
        clearErrorOnEdit(etName, tilName);
        clearErrorOnEdit(etHost, tilHost);
        clearErrorOnEdit(etPort, tilPort);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 從畫布頁被動回來（被踢 / Server 關閉 / 斷線）時告知原因
        PaintConnection.EndReason reason = PaintConnection.getInstance(this).consumeEndReason();
        if (reason != null) showEndDialog(reason);
    }

    /** 檢查欄位後在背景連線 */
    private void attemptConnect() {
        if (connecting) return;
        String name = text(etName);
        String host = text(etHost);
        String portText = text(etPort);
        boolean ok = true;

        if (name.isEmpty()) {
            tilName.setError(getString(R.string.error_name_empty));
            ok = false;
        } else if (!Protocol.isValidName(name)) {
            tilName.setError(getString(R.string.error_name_invalid));
            ok = false;
        }
        if (host.isEmpty()) {
            tilHost.setError(getString(R.string.error_host_empty));
            ok = false;
        } else if (!HOST_PATTERN.matcher(host).matches()) {
            tilHost.setError(getString(R.string.error_host_invalid));
            ok = false;
        }
        int port = -1;
        if (portText.isEmpty()) {
            tilPort.setError(getString(R.string.error_port_empty));
            ok = false;
        } else {
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException ignored) {
                port = -1;
            }
            if (port < 1 || port > 65535) {
                tilPort.setError(getString(R.string.error_port_invalid));
                ok = false;
            }
        }
        if (!ok) return;

        hideKeyboard();
        setConnecting(true);
        Log.d(TAG, "CONNECT pressed: " + name + " @ " + host + ":" + port);
        PaintConnection.getInstance(this).connect(name, host, port, new PaintConnection.ConnectCallback() {
            @Override
            public void onConnected() {
                setConnecting(false);
                if (isFinishing() || isDestroyed()) {
                    // 連線期間使用者已離開這一頁：不要留下孤兒連線
                    PaintConnection.getInstance(ClientSetupActivity.this).leave();
                    return;
                }
                startActivity(new Intent(ClientSetupActivity.this, ClientCanvasActivity.class));
            }

            @Override
            public void onFailed(PaintConnection.FailReason reason, String detail) {
                setConnecting(false);
                if (isFinishing() || isDestroyed()) return;
                Log.d(TAG, "connect failed: " + reason + " " + detail);
                if (reason == PaintConnection.FailReason.NAME_TAKEN) {
                    tilName.setError(getString(R.string.error_name_taken));
                }
                Snackbar.make(btnConnect, failText(reason, detail), Snackbar.LENGTH_LONG).show();
            }
        });
    }

    /** 失敗原因 → 中文訊息 */
    private String failText(PaintConnection.FailReason reason, String detail) {
        switch (reason) {
            case NAME_TAKEN:
                return getString(R.string.error_name_taken);
            case INVALID_NAME:
                return getString(R.string.fail_invalid_name);
            case SERVER_CLOSING:
                return getString(R.string.fail_server_closing);
            case TIMEOUT:
                return getString(R.string.fail_timeout);
            case REFUSED:
                return getString(R.string.fail_refused);
            case UNKNOWN_HOST:
                return getString(R.string.fail_unknown_host, detail);
            case NO_RESPONSE:
                return getString(R.string.fail_no_response);
            default:
                return getString(R.string.fail_io, detail);
        }
    }

    /** 被踢出 / Server 關閉 / 斷線後回到第一頁時的對話框 */
    private void showEndDialog(PaintConnection.EndReason reason) {
        int title;
        int message;
        int icon;
        if (reason == PaintConnection.EndReason.KICKED) {
            title = R.string.dialog_kicked_title;
            message = R.string.dialog_kicked_msg;
            icon = R.drawable.ic_person_remove;
        } else if (reason == PaintConnection.EndReason.SERVER_CLOSED) {
            title = R.string.dialog_server_closed_title;
            message = R.string.dialog_server_closed_msg;
            icon = R.drawable.ic_power;
        } else {
            title = R.string.dialog_server_closed_title;
            message = R.string.dialog_connection_lost_msg;
            icon = R.drawable.ic_power;
        }
        new MaterialAlertDialogBuilder(this)
                .setIcon(icon)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(R.string.btn_ok, null)
                .show();
    }

    /** 連線中：顯示 loading、停用輸入與按鈕 */
    private void setConnecting(boolean value) {
        connecting = value;
        progress.setVisibility(value ? android.view.View.VISIBLE : android.view.View.INVISIBLE);
        btnConnect.setEnabled(!value);
        btnConnect.setText(value ? R.string.btn_connecting : R.string.btn_connect);
        tilName.setEnabled(!value);
        tilHost.setEnabled(!value);
        tilPort.setEnabled(!value);
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null && getCurrentFocus() != null) {
            imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
        }
    }

    private static String text(TextInputEditText et) {
        return et.getText() == null ? "" : et.getText().toString().trim();
    }

    /** 使用者開始修改欄位時清掉錯誤 */
    private static void clearErrorOnEdit(TextInputEditText et, TextInputLayout til) {
        et.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                til.setError(null);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
    }
}
