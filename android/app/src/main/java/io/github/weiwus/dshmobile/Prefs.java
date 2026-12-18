package io.github.weiwus.dshmobile;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 本地存储：一组已配对的电脑，以及当前选中的那台。 */
public final class Prefs {

    private static final String FILE = "dsh";
    private static final String KEY_COMPUTERS = "computers";
    private static final String KEY_ACTIVE = "activeComputer";

    private final SharedPreferences sp;

    public Prefs(Context context) {
        this.sp = context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 所有已配对的电脑；首次调用会迁移旧版本只存单台电脑的数据。 */
    public List<Computer> computers() {
        String raw = sp.getString(KEY_COMPUTERS, "");
        if (raw.isEmpty()) {
            return migrateLegacy();
        }
        List<Computer> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item != null) {
                    Computer computer = Computer.fromJson(item);
                    if (!computer.endpoints.isEmpty()) {
                        out.add(computer);
                    }
                }
            }
        } catch (JSONException ignored) {
            // 存储损坏：当作没有配对
        }
        return out;
    }

    /** 旧版本只存 host/port + token，升级后变成一台名为“电脑”的记录。 */
    private List<Computer> migrateLegacy() {
        List<String> endpoints = new ArrayList<>();
        String legacy = sp.getString("endpoints", "");
        if (!legacy.isEmpty()) {
            for (String item : legacy.split("\n")) {
                String trimmed = item.trim();
                if (!trimmed.isEmpty()) {
                    endpoints.add(trimmed);
                }
            }
        } else {
            String host = sp.getString("host", "");
            if (!host.isEmpty()) {
                endpoints.add(host + ":" + sp.getInt("port", BuildConfig.DEFAULT_PORT));
            }
        }
        String token = sp.getString("token", "");
        List<Computer> out = new ArrayList<>();
        if (!endpoints.isEmpty() && !token.isEmpty()) {
            Computer computer = Computer.create("电脑", endpoints, token);
            out.add(computer);
            writeAll(out, 0);
        }
        return out;
    }

    public int activeIndex() {
        int index = sp.getInt(KEY_ACTIVE, 0);
        return Math.max(0, index);
    }

    public Computer active() {
        List<Computer> all = computers();
        if (all.isEmpty()) {
            return null;
        }
        int index = Math.min(activeIndex(), all.size() - 1);
        return all.get(index);
    }

    public void setActive(int index) {
        sp.edit().putInt(KEY_ACTIVE, Math.max(0, index)).apply();
    }

    /** 写入一台电脑；同名同地址视为同一台（更新），返回它在列表里的下标。 */
    public int upsert(Computer computer) {
        List<Computer> all = computers();
        int existing = -1;
        for (int i = 0; i < all.size(); i++) {
            Computer item = all.get(i);
            if (!computer.name.isEmpty() && computer.name.equals(item.name)) {
                existing = i;
                break;
            }
            if (item.endpoints.equals(computer.endpoints)) {
                existing = i;
                break;
            }
        }
        if (existing >= 0) {
            all.set(existing, computer);
        } else {
            all.add(computer);
            existing = all.size() - 1;
        }
        writeAll(all, existing);
        return existing;
    }

    /** 用当前这台电脑的配置覆盖它自己（编辑地址/配对码）。 */
    public void updateActive(Computer computer) {
        List<Computer> all = computers();
        if (all.isEmpty()) {
            upsert(computer);
            return;
        }
        int index = Math.min(activeIndex(), all.size() - 1);
        all.set(index, computer);
        writeAll(all, index);
    }

    public void removeAt(int index) {
        List<Computer> all = computers();
        if (index < 0 || index >= all.size()) {
            return;
        }
        all.remove(index);
        int next = Math.min(Math.max(0, index - 1), Math.max(0, all.size() - 1));
        writeAll(all, next);
    }

    private void writeAll(List<Computer> computers, int activeIndex) {
        JSONArray array = new JSONArray();
        for (Computer computer : computers) {
            array.put(computer.toJson());
        }
        sp.edit()
                .putString(KEY_COMPUTERS, array.toString())
                .putInt(KEY_ACTIVE, Math.max(0, activeIndex))
                .apply();
    }

    public boolean paired() {
        return !computers().isEmpty();
    }

    // ---- 供 Api 使用：当前这台电脑 ----

    public List<String> endpoints() {
        Computer computer = active();
        return computer == null ? new ArrayList<>() : new ArrayList<>(computer.endpoints);
    }

    public String token() {
        Computer computer = active();
        return computer == null ? "" : computer.token;
    }

    public void clear() {
        sp.edit().remove(KEY_COMPUTERS).remove(KEY_ACTIVE).apply();
    }

    /** 解析用户输入：每行一个，也接受逗号/空格/分号分隔。
     * 支持 `host`、`host:port`、`http://host`、`https://host:port` 等写法。 */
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
            String endpoint = normalizeEndpoint(piece, fallbackPort);
            if (endpoint != null && !out.contains(endpoint)) {
                out.add(endpoint);
            }
        }
        return out;
    }

    /**
     * 归一化成一个完整地址：`协议://主机:端口`。
     * 没写协议按 http；写了 https 又没写端口则用 443，其余用表单里的端口。
     */
    public static String normalizeEndpoint(String raw, int fallbackPort) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }

        String scheme = "http";
        if (value.startsWith("https://")) {
            scheme = "https";
            value = value.substring(8);
        } else if (value.startsWith("http://")) {
            value = value.substring(7);
        }
        // 保留路径前缀（例如没有伪静态时的 /index.php），只去掉末尾斜杠
        String path = "";
        int slash = value.indexOf('/');
        if (slash >= 0) {
            path = value.substring(slash);
            value = value.substring(0, slash);
            while (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
        }
        if (value.isEmpty()) {
            return null;
        }

        String host = value;
        int port = -1;
        int colon = value.lastIndexOf(':');
        if (colon > 0 && colon < value.length() - 1) {
            try {
                port = Integer.parseInt(value.substring(colon + 1));
                host = value.substring(0, colon);
            } catch (NumberFormatException ignored) {
                port = -1;
            }
        }
        if (host.isEmpty()) {
            return null;
        }
        if (port <= 0) {
            port = "https".equals(scheme) ? 443 : fallbackPort;
        }
        if (port > 65535) {
            return null;
        }
        return scheme + "://" + host + ":" + port + path;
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
