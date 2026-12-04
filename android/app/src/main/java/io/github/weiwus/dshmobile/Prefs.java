package io.github.weiwus.dshmobile;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/** 手机端保存的桥接连接信息：一组候选地址 + 一个配对令牌。 */
public final class Prefs {

    private static final String FILE = "dsh";

    private final SharedPreferences sp;

    public Prefs(Context context) {
        this.sp = context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public String token() {
        return sp.getString("token", "");
    }

    /** 候选地址，形如 192.168.1.5:8720，按填写顺序尝试。 */
    public List<String> endpoints() {
        List<String> out = new ArrayList<>();
        String raw = sp.getString("endpoints", "");
        if (!raw.isEmpty()) {
            for (String item : raw.split("\n")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
            return out;
        }
        // 兼容更早的只存 host + port 的版本
        String host = sp.getString("host", "");
        if (!host.isEmpty()) {
            out.add(host + ":" + sp.getInt("port", BuildConfig.DEFAULT_PORT));
        }
        return out;
    }

    public boolean paired() {
        return !endpoints().isEmpty() && !token().isEmpty();
    }

    public void save(List<String> endpoints, String token) {
        StringBuilder joined = new StringBuilder();
        for (String endpoint : endpoints) {
            if (joined.length() > 0) {
                joined.append('\n');
            }
            joined.append(endpoint);
        }
        sp.edit()
                .putString("endpoints", joined.toString())
                .putString("token", token == null ? "" : token.trim())
                .apply();
    }

    public void clear() {
        sp.edit().clear().apply();
    }

    /** 解析用户输入：每行一个，也接受逗号/空格/分号分隔；可写成 host 或 host:port。 */
    public static List<String> parse(String rawAddresses, String rawPort) {
        int fallbackPort = BuildConfig.DEFAULT_PORT;
        try {
            int parsed = Integer.parseInt(rawPort == null ? "" : rawPort.trim());
            if (parsed > 0 && parsed <= 65535) {
                fallbackPort = parsed;
            }
        } catch (NumberFormatException ignored) {
            // 用默认端口
        }

        List<String> out = new ArrayList<>();
        if (rawAddresses == null) {
            return out;
        }
        for (String piece : rawAddresses.split("[\\s,;、]+")) {
            String host = normalizeHost(piece);
            if (host.isEmpty()) {
                continue;
            }
            int port = fallbackPort;
            int colon = host.lastIndexOf(':');
            if (colon > 0 && colon < host.length() - 1) {
                try {
                    port = Integer.parseInt(host.substring(colon + 1));
                    host = host.substring(0, colon);
                } catch (NumberFormatException ignored) {
                    // 保留原样，按整串当主机名
                }
            }
            if (host.isEmpty() || port <= 0 || port > 65535) {
                continue;
            }
            String endpoint = host + ":" + port;
            if (!out.contains(endpoint)) {
                out.add(endpoint);
            }
        }
        return out;
    }

    /** 允许用户直接粘贴 “192.168.1.5”、“http://192.168.1.5:8720/” 这类写法。 */
    public static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String value = raw.trim();
        if (value.startsWith("http://")) {
            value = value.substring(7);
        } else if (value.startsWith("https://")) {
            value = value.substring(8);
        }
        int slash = value.indexOf('/');
        if (slash >= 0) {
            value = value.substring(0, slash);
        }
        return value;
    }
}
