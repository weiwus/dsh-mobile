package biz.zhengshi.dshmobile;

import android.content.Context;
import android.content.SharedPreferences;

/** 手机端保存的桥接连接信息。 */
public final class Prefs {

    private static final String FILE = "dsh";

    private final SharedPreferences sp;

    public Prefs(Context context) {
        this.sp = context.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public String host() {
        return sp.getString("host", "");
    }

    public int port() {
        return sp.getInt("port", BuildConfig.DEFAULT_PORT);
    }

    public String token() {
        return sp.getString("token", "");
    }

    public boolean paired() {
        return !host().isEmpty() && !token().isEmpty();
    }

    public void save(String rawAddress, int port, String token) {
        String host = normalizeHost(rawAddress);
        sp.edit()
                .putString("host", host)
                .putInt("port", port)
                .putString("token", token == null ? "" : token.trim())
                .apply();
    }

    public void clear() {
        sp.edit().clear().apply();
    }

    /** 允许用户直接粘贴 “192.168.1.5”、“http://192.168.1.5:8720/” 这类写法。 */
    public static String normalizeHost(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.startsWith("http://")) {
            s = s.substring(7);
        } else if (s.startsWith("https://")) {
            s = s.substring(8);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        return s;
    }

    public String baseUrl() {
        return "http://" + host() + ":" + port() + "/v1/";
    }

    public String displayAddress() {
        return host() + ":" + port();
    }
}
