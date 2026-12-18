package io.github.weiwus.dshmobile;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.textfield.TextInputEditText;

import java.io.IOException;
import java.util.List;

/** 配对页：填电脑地址与配对码，测试通过后进入会话列表。 */
public class PairActivity extends AppCompatActivity {

    private static final String EXTRA_REPAIR = "repair";
    private static final String EXTRA_ADD = "add";

    private TextInputEditText etName;
    private TextInputEditText etHost;
    private TextInputEditText etPort;
    private TextInputEditText etToken;
    private MaterialButton btnConnect;
    private TextView tvStatus;
    private com.google.android.material.checkbox.MaterialCheckBox cbTrustAll;

    private boolean editingActive;

    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Prefs prefs = new Prefs(this);
        boolean deepLink = isPairLink(getIntent().getData());
        editingActive = getIntent().getBooleanExtra(EXTRA_REPAIR, false);
        boolean adding = getIntent().getBooleanExtra(EXTRA_ADD, false);
        if (prefs.paired() && !deepLink && !editingActive && !adding) {
            openSessions();
            return;
        }

        setContentView(R.layout.activity_pair);
        etName = findViewById(R.id.etName);
        etHost = findViewById(R.id.etHost);
        etPort = findViewById(R.id.etPort);
        etToken = findViewById(R.id.etToken);
        btnConnect = findViewById(R.id.btnConnect);
        tvStatus = findViewById(R.id.tvStatus);
        cbTrustAll = findViewById(R.id.cbTrustAll);
        TextView tvVersion = findViewById(R.id.tvVersion);
        tvVersion.setText("DSH 随行 v" + BuildConfig.VERSION_NAME + "（build " + BuildConfig.VERSION_CODE + "）");

        if (editingActive) {
            Computer current = prefs.active();
            if (current != null) {
                etName.setText(current.name);
                StringBuilder joined = new StringBuilder();
                for (String endpoint : current.endpoints) {
                    if (joined.length() > 0) {
                        joined.append('\n');
                    }
                    joined.append(endpoint);
                }
                etHost.setText(joined.toString());
                etToken.setText(current.token);
                cbTrustAll.setChecked(current.trustAll);
            }
        }
        etPort.setText(String.valueOf(BuildConfig.DEFAULT_PORT));

        btnConnect.setOnClickListener(v -> connect());

        if (deepLink) {
            android.net.Uri link = getIntent().getData();
            String linkHost = link.getQueryParameter("host");
            String linkPort = link.getQueryParameter("port");
            String linkToken = link.getQueryParameter("token");
            if (linkHost != null) {
                etHost.setText(linkHost);
            }
            if (linkPort != null) {
                etPort.setText(linkPort);
            }
            if (linkToken != null) {
                etToken.setText(linkToken);
            }
            if (linkHost != null && linkToken != null) {
                connect();
            }
        }
    }

    private static boolean isPairLink(android.net.Uri uri) {
        return uri != null && "dshmobile".equals(uri.getScheme()) && "pair".equals(uri.getHost());
    }

    private void connect() {
        final String typedName = text(etName);
        String rawAddresses = text(etHost);
        String rawPort = text(etPort);
        String token = text(etToken);

        final List<String> endpoints = Prefs.parse(rawAddresses, rawPort);
        if (endpoints.isEmpty()) {
            showError("请填写电脑地址，例如 192.168.1.5；可以填多个，每行一个");
            return;
        }
        if (token.isEmpty()) {
            showError("请填写配对码（电脑上桥接启动时会显示）");
            return;
        }

        btnConnect.setEnabled(false);
        btnConnect.setText("正在连接…");
        tvStatus.setVisibility(View.VISIBLE);
        tvStatus.setTextColor(getColor(R.color.text_secondary));
        tvStatus.setText(endpoints.size() == 1
                ? "正在连接 " + endpoints.get(0) + " …"
                : "正在同时探测 " + endpoints.size() + " 个地址…");

        final String finalToken = token;
        final boolean trustAll = cbTrustAll.isChecked();

        new Thread(() -> {
            // 先在内存里试，成功了才写配置——中途放弃不会影响原来的连接
            Api api = new Api(this, endpoints, finalToken, trustAll);
            boolean connected = api.connect();
            final String report = api.probeReport();

            if (!connected) {
                final boolean wrongToken = api.anyUnauthorized();
                main.post(() -> {
                    showError("连不上电脑\n\n" + report + "\n"
                            + (wrongToken
                            ? "有地址能连上，但配对码被拒绝：请重新核对电脑上的配对码。"
                            : "检查：手机与电脑在同一 Wi-Fi，或都连在同一虚拟网（ZeroTier/Tailscale）；"
                              + "电脑上的桥接是否在运行（端口是否被防火墙拦住）。"));
                    btnConnect.setEnabled(true);
                    btnConnect.setText(R.string.action_pair);
                });
                return;
            }

            try {
                Model.Ping ping = api.ping();
                final String address = api.activeAddress();
                String name = typedName.isEmpty()
                        ? (ping.machine.isEmpty() ? endpoints.get(0) : ping.machine)
                        : typedName;
                Computer computer = Computer.create(name, endpoints, finalToken);
                computer.trustAll = trustAll;
                Prefs store = new Prefs(this);
                if (editingActive) {
                    store.updateActive(computer);
                } else {
                    store.upsert(computer);
                }
                main.post(() -> {
                    Toast.makeText(this,
                            "已添加「" + name + "」· " + address
                                    + "（" + ping.sessions + " 个会话）",
                            Toast.LENGTH_SHORT).show();
                    openSessions();
                });
            } catch (Exception e) {
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "连上了，但读取失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> {
                    showError(message + "\n\n" + report);
                    btnConnect.setEnabled(true);
                    btnConnect.setText(R.string.action_pair);
                });
            }
        }, "dsh-pair").start();
    }

    private void showError(String message) {
        tvStatus.setVisibility(View.VISIBLE);
        tvStatus.setTextColor(getColor(R.color.danger));
        tvStatus.setText(message);
    }

    private void openSessions() {
        startActivity(new Intent(this, SessionsActivity.class));
        finish();
    }

    private static String text(TextInputEditText view) {
        return view.getText() == null ? "" : view.getText().toString().trim();
    }
}
