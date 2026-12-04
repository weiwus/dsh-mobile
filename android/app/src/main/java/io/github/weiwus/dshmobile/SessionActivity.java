package io.github.weiwus.dshmobile;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;

/** 单个会话：实时进度流 + 提交新指令。 */
public class SessionActivity extends AppCompatActivity {

    public static final String EXTRA_ID = "session_id";
    public static final String EXTRA_TITLE = "session_title";

    private static final long RECONNECT_MS = 2500L;

    private Api api;
    private MessagesAdapter adapter;
    private RecyclerView list;
    private LinearLayoutManager layoutManager;
    private MaterialToolbar toolbar;
    private EditText etInput;
    private MaterialButton btnSend;
    private TextView stateText;
    private BalanceBadge balanceBadge;

    private final Handler main = new Handler(Looper.getMainLooper());

    private String sessionId = "";
    private String cursor = "";
    private Closeable stream;
    private boolean destroyed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        sessionId = getIntent().getStringExtra(EXTRA_ID);
        if (TextUtils.isEmpty(sessionId)) {
            finish();
            return;
        }
        api = new Api(this);

        setContentView(R.layout.activity_session);
        toolbar = findViewById(R.id.toolbar);
        list = findViewById(R.id.list);
        stateText = findViewById(R.id.stateText);
        etInput = findViewById(R.id.etInput);
        btnSend = findViewById(R.id.btnSend);

        String title = getIntent().getStringExtra(EXTRA_TITLE);
        toolbar.setTitle(TextUtils.isEmpty(title) ? "会话" : title);
        toolbar.setNavigationOnClickListener(v -> finish());

        adapter = new MessagesAdapter(this);
        layoutManager = new LinearLayoutManager(this);
        layoutManager.setStackFromEnd(true);
        list.setLayoutManager(layoutManager);
        list.setAdapter(adapter);

        btnSend.setOnClickListener(v -> send());

        balanceBadge = BalanceBadge.install(this, toolbar, api);

        loadInitial();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (balanceBadge != null) {
            balanceBadge.start();
        }
    }

    @Override
    protected void onPause() {
        if (balanceBadge != null) {
            balanceBadge.stop();
        }
        super.onPause();
    }

    private void loadInitial() {
        new Thread(() -> {
            try {
                if (!api.isConnected() && !api.connect()) {
                    throw new IOException("连不上电脑：所有地址都试过了");
                }
                Model.Snapshot snapshot = api.snapshot(sessionId);
                main.post(() -> {
                    adapter.setAll(snapshot.messages);
                    cursor = snapshot.cursor;
                    stateText.setVisibility(View.GONE);
                    applyStatus(snapshot.session);
                    scrollToBottom();
                    startStream();
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "连不上电脑：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> stateText.setText(message));
            }
        }, "dsh-snapshot").start();
    }

    private void startStream() {
        closeStream();
        if (destroyed) {
            return;
        }
        stream = api.stream(sessionId, cursor, new Api.SseListener() {
            @Override
            public void onEvent(String event, JSONObject data) {
                main.post(() -> applyEvent(event, data));
            }

            @Override
            public void onClosed() {
                main.post(() -> {
                    if (destroyed) {
                        return;
                    }
                    toolbar.setSubtitle("连接已断开，正在重连…");
                    scheduleReconnect();
                });
            }

            @Override
            public void onError(String message) {
                main.post(() -> {
                    if (destroyed) {
                        return;
                    }
                    toolbar.setSubtitle("连接中断：" + message);
                    scheduleReconnect();
                });
            }
        });
    }

    private void scheduleReconnect() {
        main.removeCallbacks(reconnectTask);
        main.postDelayed(reconnectTask, RECONNECT_MS);
    }

    private final Runnable reconnectTask = () -> {
        if (destroyed) {
            return;
        }
        new Thread(() -> {
            boolean ok = api.isConnected() || api.connect();
            main.post(() -> {
                if (destroyed) {
                    return;
                }
                if (ok) {
                    startStream();
                } else {
                    scheduleReconnect();
                }
            });
        }, "dsh-reconnect").start();
    };

    private void applyEvent(String event, JSONObject data) {
        if (data == null) {
            return;
        }
        switch (event) {
            case "snapshot": {
                Model.Snapshot snapshot = Model.Snapshot.from(data);
                adapter.setAll(snapshot.messages);
                cursor = snapshot.cursor;
                applyStatus(snapshot.session);
                scrollToBottom();
                break;
            }
            case "append": {
                JSONObject message = data.optJSONObject("message");
                boolean stick = isNearBottom();
                if (message != null) {
                    adapter.append(Model.Msg.from(message));
                }
                cursor = data.optString("cursor", cursor);
                if (stick) {
                    scrollToBottom();
                }
                break;
            }
            case "status": {
                JSONObject session = data.optJSONObject("session");
                if (session != null) {
                    applyStatus(Model.Session.from(session));
                }
                break;
            }
            default:
                break;
        }
    }

    private void applyStatus(Model.Session session) {
        toolbar.setSubtitle(getString(Ui.statusLabel(session.status)));
    }

    private void send() {
        String text = etInput.getText().toString().trim();
        if (text.isEmpty()) {
            return;
        }
        btnSend.setEnabled(false);
        new Thread(() -> {
            try {
                api.prompt(sessionId, text);
                main.post(() -> {
                    etInput.setText("");
                    btnSend.setEnabled(true);
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "发送失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> {
                    btnSend.setEnabled(true);
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                });
            }
        }, "dsh-prompt").start();
    }

    private boolean isNearBottom() {
        if (adapter.getItemCount() == 0) {
            return true;
        }
        return layoutManager.findLastVisibleItemPosition() >= adapter.getItemCount() - 2;
    }

    private void scrollToBottom() {
        list.post(() -> {
            int count = adapter.getItemCount();
            if (count > 0) {
                list.scrollToPosition(count - 1);
            }
        });
    }

    private void closeStream() {
        if (stream != null) {
            try {
                stream.close();
            } catch (Exception ignored) {
                // 关闭流不需要向用户报告
            }
            stream = null;
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        main.removeCallbacksAndMessages(null);
        closeStream();
        super.onDestroy();
    }
}
