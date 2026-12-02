package com.aiot.paint.server;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.inputmethod.EditorInfo;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

/**
 * Server 第一頁：輸入 Server 名稱（不可空白），顯示固定 Port 6200，按 START SERVER 進入畫布頁。
 */
public class ServerSetupActivity extends AppCompatActivity {

    private TextInputLayout tilName;
    private TextInputEditText etName;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_server_setup);
        UiUtils.applyInsets(findViewById(R.id.root), true);

        tilName = findViewById(R.id.tilName);
        etName = findViewById(R.id.etName);
        Chip chipPort = findViewById(R.id.chipPort);
        MaterialButton btnStart = findViewById(R.id.btnStart);

        chipPort.setText(getString(R.string.label_port, Protocol.DEFAULT_PORT));
        btnStart.setOnClickListener(v -> startServer());
        etName.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                startServer();
                return true;
            }
            return false;
        });
        // 使用者開始修改就清掉錯誤提示
        etName.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                tilName.setError(null);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
    }

    /** 檢查名稱後開啟畫布頁（空白或含非法字元時不准進入並提示） */
    private void startServer() {
        String name = etName.getText() == null ? "" : etName.getText().toString().trim();
        if (name.isEmpty()) {
            tilName.setError(getString(R.string.error_name_empty));
            return;
        }
        if (!Protocol.isValidName(name)) {
            tilName.setError(getString(R.string.error_name_invalid));
            return;
        }
        tilName.setError(null);
        Intent intent = new Intent(this, ServerCanvasActivity.class);
        intent.putExtra(ServerCanvasActivity.EXTRA_SERVER_NAME, name);
        startActivity(intent);
    }
}
