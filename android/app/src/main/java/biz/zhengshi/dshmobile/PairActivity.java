package biz.zhengshi.dshmobile;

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

        if (!prefs.host().isEmpty()) {
            etHost.setText(prefs.host());
        }
        etPort.setText(String.valueOf(prefs.port()));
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
        String rawHost = text(etHost);
        String rawPort = text(etPort);
        String token = text(etToken);

        String host = Prefs.normalizeHost(rawHost);
        int port = 0;
        int colon = host.lastIndexOf(':');
        if (colon > 0 && colon < host.length() - 1) {
            try {
                port = Integer.parseInt(host.substring(colon + 1));
                host = host.substring(0, colon);
            } catch (NumberFormatException ignored) {
                port = 0;
            }
        }
        if (port == 0) {
            try {
                port = Integer.parseInt(rawPort);
            } catch (NumberFormatException ignored) {
                port = BuildConfig.DEFAULT_PORT;
            }
        }

        if (host.isEmpty()) {
            showError("请填写电脑地址，例如 192.168.1.5");
            return;
        }
        if (token.isEmpty()) {
            showError("请填写配对码（电脑上桥接启动时会显示）");
            return;
        }
        if (port <= 0 || port > 65535) {
            showError("端口不对");
            return;
        }

        btnConnect.setEnabled(false);
        btnConnect.setText("正在连接…");
        tvStatus.setVisibility(View.VISIBLE);
        tvStatus.setTextColor(getColor(R.color.text_secondary));
        tvStatus.setText("正在连接 " + host + ":" + port + " …");

        final String finalHost = host;
        final int finalPort = port;
        final String finalToken = token;

        new Thread(() -> {
            Prefs candidate = new Prefs(this);
            candidate.save(finalHost, finalPort, finalToken);
            Api api = new Api(this);
            try {
                Model.Ping ping = api.ping();
                main.post(() -> {
                    Toast.makeText(this,
                            "已连接 · " + (ping.machine.isEmpty() ? finalHost : ping.machine)
                                    + "（" + ping.sessions + " 个会话）",
                            Toast.LENGTH_SHORT).show();
                    openSessions();
                });
            } catch (Exception e) {
                candidate.clear();
                String message = e instanceof Api.Failure
                        ? e.getMessage()
                        : "连不上电脑：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                main.post(() -> {
                    showError(message + "\n\n检查：手机和电脑在同一个 Wi-Fi；电脑上的桥接正在运行；配对码没抄错。");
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
