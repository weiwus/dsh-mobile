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

    private TextInputEditText etHost;
    private TextInputEditText etPort;
    private TextInputEditText etToken;
    private MaterialButton btnConnect;
    private TextView tvStatus;

    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Prefs prefs = new Prefs(this);
        boolean deepLink = isPairLink(getIntent().getData());
        if (prefs.paired() && !deepLink && !getIntent().getBooleanExtra("repair", false)) {
            openSessions();
            return;
        }

        setContentView(R.layout.activity_pair);
        etHost = findViewById(R.id.etHost);
        etPort = findViewById(R.id.etPort);
        etToken = findViewById(R.id.etToken);
        btnConnect = findViewById(R.id.btnConnect);
        tvStatus = findViewById(R.id.tvStatus);
        TextView tvVersion = findViewById(R.id.tvVersion);
        tvVersion.setText("DSH 随行 v" + BuildConfig.VERSION_NAME + "（build " + BuildConfig.VERSION_CODE + "）");

        java.util.List<String> saved = prefs.endpoints();
        if (!saved.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (String endpoint : saved) {
                if (joined.length() > 0) {
                    joined.append('\n');
                }
                joined.append(endpoint);
            }
            etHost.setText(joined.toString());
        }
        etPort.setText(String.valueOf(BuildConfig.DEFAULT_PORT));
        if (!prefs.token().isEmpty()) {
            etToken.setText(prefs.token());
        }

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

        new Thread(() -> {
            // 先在内存里试，成功了才写配置——中途放弃不会影响原来的连接
            Api api = new Api(this, endpoints, finalToken);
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
                new Prefs(this).save(endpoints, finalToken);
                main.post(() -> {
                    Toast.makeText(this,
                            "已连接 " + address
                                    + " · " + (ping.machine.isEmpty() ? "" : ping.machine)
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
