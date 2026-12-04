package io.github.weiwus.dshmobile;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

/**
 * 电脑端桥接的 HTTP 客户端。所有方法都会阻塞，请在子线程调用。
 *
 * 手机可能同时存着局域网和 ZeroTier/VPN 两个地址：{@link #connect()} 会逐个探测，
 * 选中第一个能回话的，后续请求都用它。
 */
public final class Api {

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    public interface SseListener {
        void onEvent(String event, JSONObject data);

        void onClosed();

        void onError(String message);
    }

    /** 电脑端返回的、可以展示给用户的失败。 */
    public static final class Failure extends Exception {
        public final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final Prefs prefs;
    private final List<String> endpoints;
    private final OkHttpClient client;
    private final OkHttpClient streamClient;
    private final OkHttpClient probeClient;

    /** 当前选中的地址下标；-1 表示还没连上。并行探测会跨线程写，故 volatile。 */
    private volatile int activeIndex = -1;

    public Api(Context context) {
        this.prefs = new Prefs(context);
        this.endpoints = new ArrayList<>(prefs.endpoints());
        this.client = new OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build();
        this.streamClient = new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build();
        this.probeClient = new OkHttpClient.Builder()
                // ZeroTier/Tailscale 冷启动握手可能超过 1.5 秒，给宽一点
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .build();
    }

    public Prefs prefs() {
        return prefs;
    }

    public List<String> endpoints() {
        return endpoints;
    }

    public boolean isConnected() {
        return activeIndex >= 0 && activeIndex < endpoints.size();
    }

    public String activeAddress() {
        if (isConnected()) {
            return endpoints.get(activeIndex);
        }
        return endpoints.isEmpty() ? "" : endpoints.get(0);
    }

    /** 标记当前地址不可用，下次请求前会重新挑一个。 */
    public void disconnect() {
        activeIndex = -1;
    }

    /**
     * 探测所有候选地址，用最先回话的那个。阻塞，需要在子线程调用。
     *
     * 并行而不是逐个试：在外面时局域网地址要等到超时才轮到 ZeroTier，
     * 串行会让"明明能连"变成"两个都连不上"。
     */
    public boolean connect() {
        if (endpoints.isEmpty()) {
            return false;
        }
        final int size = endpoints.size();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger winner = new AtomicInteger(-1);

        for (int i = 0; i < size; i++) {
            final int index = i;
            Thread thread = new Thread(() -> {
                if (latch.getCount() == 0) {
                    return;
                }
                if (probe(endpoints.get(index)) && winner.compareAndSet(-1, index)) {
                    activeIndex = index;
                    latch.countDown();
                }
            }, "dsh-probe-" + i);
            thread.setDaemon(true);
            thread.start();
        }

        boolean connected;
        try {
            connected = latch.await(8, TimeUnit.SECONDS) && winner.get() >= 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            connected = false;
        }
        if (!connected) {
            activeIndex = -1;
        }
        return connected;
    }

    private boolean probe(String endpoint) {
        Request request = new Request.Builder()
                .url("http://" + endpoint + "/v1/ping")
                .header("Authorization", "Bearer " + prefs.token())
                .build();
        try (Response response = probeClient.newCall(request).execute()) {
            return response.isSuccessful();
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------- 接口 ----------------

    public Model.Ping ping() throws IOException, Failure {
        return Model.Ping.from(execGet("ping"));
    }

    public Model.Balance balance() throws IOException, Failure {
        return Model.Balance.from(execGet("balance"));
    }

    public List<Model.Session> sessions() throws IOException, Failure {
        JSONObject root = execGet("sessions");
        JSONArray arr = root.optJSONArray("sessions");
        List<Model.Session> out = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    out.add(Model.Session.from(item));
                }
            }
        }
        return out;
    }

    public Model.Snapshot snapshot(String sessionId) throws IOException, Failure {
        return Model.Snapshot.from(execGet("sessions/" + encode(sessionId)));
    }

    public void prompt(String sessionId, String text) throws IOException, Failure {
        if (!isConnected() && !connect()) {
            throw new IOException("连不上电脑：所有地址都试过了");
        }
        JSONObject body = new JSONObject();
        try {
            body.put("text", text);
        } catch (JSONException ignored) {
            // 不会发生：key 与值都是普通字符串
        }
        Request request = new Request.Builder()
                .url(baseUrl() + "sessions/" + encode(sessionId) + "/prompt")
                .header("Authorization", "Bearer " + prefs.token())
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        exec(request);
    }

    /** 订阅实时进度；返回的对象用于断开。 */
    public Closeable stream(final String sessionId, final String cursor, final SseListener listener) {
        if (!isConnected()) {
            connect();
        }
        final String url = baseUrl() + "sessions/" + encode(sessionId)
                + "/stream?cursor=" + encode(cursor == null ? "" : cursor);
        final Request request = new Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + prefs.token())
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .build();
        final Call call = streamClient.newCall(request);

        Thread worker = new Thread(() -> {
            try (Response response = call.execute()) {
                if (!response.isSuccessful()) {
                    listener.onError(errorMessage(response.code(), ""));
                    return;
                }
                ResponseBody body = response.body();
                if (body == null) {
                    listener.onError("电脑没有返回内容");
                    return;
                }
                BufferedSource source = body.source();
                String event = null;
                StringBuilder data = new StringBuilder();
                String line;
                while ((line = source.readUtf8Line()) != null) {
                    if (line.isEmpty()) {
                        if (data.length() > 0) {
                            try {
                                listener.onEvent(event == null ? "message" : event, new JSONObject(data.toString()));
                            } catch (JSONException ignored) {
                                // 半截数据，丢弃
                            }
                        }
                        event = null;
                        data.setLength(0);
                    } else if (line.startsWith("event:")) {
                        event = line.substring(6).trim();
                    } else if (line.startsWith("data:")) {
                        String value = line.substring(5);
                        if (value.startsWith(" ")) {
                            value = value.substring(1);
                        }
                        if (data.length() > 0) {
                            data.append('\n');
                        }
                        data.append(value);
                    }
                }
                listener.onClosed();
            } catch (IOException e) {
                if (call.isCanceled() || Thread.currentThread().isInterrupted()) {
                    return;
                }
                disconnect();
                listener.onError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }, "dsh-sse");
        worker.setDaemon(true);
        worker.start();

        return () -> {
            call.cancel();
            worker.interrupt();
        };
    }

    // ---------------- 内部 ----------------

    private String baseUrl() {
        if (endpoints.isEmpty()) {
            return "";
        }
        int index = isConnected() ? activeIndex : 0;
        return "http://" + endpoints.get(index) + "/v1/";
    }

    private Request get(String path) {
        return new Request.Builder()
                .url(baseUrl() + path)
                .header("Authorization", "Bearer " + prefs.token())
                .header("Accept", "application/json")
                .get()
                .build();
    }

    /** 先确保有可用地址，再发 GET。 */
    private JSONObject execGet(String path) throws IOException, Failure {
        if (!isConnected() && !connect()) {
            throw new IOException("连不上电脑：所有地址都试过了");
        }
        return exec(get(path));
    }

    private JSONObject exec(Request request) throws IOException, Failure {
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            String text = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                if (response.code() >= 500) {
                    // 服务端问题通常不是地址问题，但地址换了也该重挑一次
                    disconnect();
                }
                throw new Failure(response.code(), errorMessage(response.code(), text));
            }
            try {
                return new JSONObject(text);
            } catch (JSONException e) {
                throw new Failure(0, "电脑返回的内容无法解析");
            }
        } catch (IOException e) {
            disconnect();
            throw e;
        }
    }

    public static String errorMessage(int status, String body) {
        if (status == 401) {
            return "配对码不对，请在电脑上重新查看";
        }
        if (status == 403) {
            return "电脑拒绝了这台手机";
        }
        if (status == 404) {
            return "电脑上没有这个接口（桥接版本太旧？）";
        }
        if (status >= 500) {
            return "电脑端出错（HTTP " + status + "）";
        }
        String snippet = body == null ? "" : body.trim();
        if (snippet.length() > 120) {
            snippet = snippet.substring(0, 120);
        }
        return snippet.isEmpty() ? ("HTTP " + status) : ("HTTP " + status + " " + snippet);
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return "";
        }
    }
}
