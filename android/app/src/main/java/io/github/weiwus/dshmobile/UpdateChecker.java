package io.github.weiwus.dshmobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** 从 GitHub Releases 查最新版本。 */
public final class UpdateChecker {

    private static final String LATEST_URL =
            "https://api.github.com/repos/weiwus/dsh-mobile/releases/latest";

    private static final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    public static final class Release {
        public String version = "";
        public String notes = "";
        public String apkName = "";
        public String apkUrl = "";
        public long apkSize = 0L;
    }

    private UpdateChecker() {
    }

    public static OkHttpClient client() {
        return http;
    }

    public static Release latest() throws IOException {
        Request request = new Request.Builder()
                .url(LATEST_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "dsh-mobile")
                .build();
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("GitHub 返回 HTTP " + response.code());
            }
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            JSONObject json;
            try {
                json = new JSONObject(text);
            } catch (JSONException e) {
                throw new IOException("GitHub 返回的内容无法解析");
            }

            Release release = new Release();
            String tag = json.optString("tag_name", "");
            release.version = tag.startsWith("v") ? tag.substring(1) : tag;
            release.notes = json.optString("body", "");

            JSONArray assets = json.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset == null) {
                        continue;
                    }
                    String name = asset.optString("name", "");
                    if (name.endsWith(".apk")) {
                        release.apkName = name;
                        release.apkUrl = asset.optString("browser_download_url", "");
                        release.apkSize = asset.optLong("size", 0L);
                        break;
                    }
                }
            }
            return release;
        }
    }

    /** 版本号比较：a 比 b 新返回 true。只比对前三段数字。 */
    public static boolean isNewer(String a, String b) {
        int[] left = parse(a);
        int[] right = parse(b);
        for (int i = 0; i < 3; i++) {
            int x = i < left.length ? left[i] : 0;
            int y = i < right.length ? right[i] : 0;
            if (x != y) {
                return x > y;
            }
        }
        return false;
    }

    private static int[] parse(String version) {
        if (version == null) {
            return new int[0];
        }
        String value = version.startsWith("v") ? version.substring(1) : version;
        int dash = value.indexOf('-');
        if (dash >= 0) {
            value = value.substring(0, dash);
        }
        String[] parts = value.split("\\.");
        int[] out = new int[Math.min(parts.length, 3)];
        for (int i = 0; i < out.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }
}
