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

    /** 所有地址共用的默认令牌。 */
    private final String token;
    /** 与 endpoints 一一对应的令牌（可能为空）。 */
    private final List<String> endpointTokens;
    /** 当前选中地址实际使用的令牌：connect() 选定地址后更新。 */
    private volatile String activeToken;

    /** 每个地址最近一次探测的结果，用来给用户一个能看懂的错误报告。 */
    private final java.util.Map<String, String> probeResults =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>());

    /** 每个地址探测出来的接口形态：hub（/api/v1，中心 API）或 bridge（/v1，直连桥接/中继）。 */
    private final java.util.Map<String, String> modes = new java.util.concurrent.ConcurrentHashMap<>();

    /** 当前选中的地址下标；-1 表示还没连上。并行探测会跨线程写，故 volatile。 */
    private volatile int activeIndex = -1;

    public Api(Context context) {
        this(context, null, null, new Prefs(context).active() != null && new Prefs(context).active().trustAll, null);
    }

    public Api(Context context, List<String> endpoints, String token) {
        this(context, endpoints, token, false, null);
    }

    public Api(Context context, List<String> endpoints, String token, boolean trustAll) {
        this(context, endpoints, token, trustAll, null);
    }

    /** 配对页用：先在内存里试一组地址和令牌，成功了才写配置。 */
    public Api(Context context, List<String> endpoints, String token, boolean trustAll, List<String> endpointTokens) {
        this.prefs = new Prefs(context);
        this.endpoints = new ArrayList<>(endpoints != null ? endpoints : prefs.endpoints());
        this.token = token != null ? token : prefs.token();
        List<String> incoming = endpointTokens;
        if (incoming == null && token == null) {
            Computer active = prefs.active();
            incoming = active != null ? active.endpointTokens : null;
        }
        this.endpointTokens = incoming != null ? new ArrayList<>(incoming) : new ArrayList<>();
        this.activeToken = this.token;
        OkHttpClient.Builder first = new OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS);
        OkHttpClient.Builder second = new OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true);
        OkHttpClient.Builder third = new OkHttpClient.Builder()
                // ZeroTier/Tailscale 冷启动握手可能超过 1.5 秒，给宽一点
                .connectTimeout(2500, TimeUnit.MILLISECONDS)
                .readTimeout(3500, TimeUnit.MILLISECONDS)
                .callTimeout(6, TimeUnit.SECONDS);
        if (trustAll) {
            allowAllTls(first);
            allowAllTls(second);
            allowAllTls(third);
        }
        this.client = first.build();
        this.streamClient = second.build();
        this.probeClient = third.build();
    }

    /** 用户在选择自建中继时显式勾选；只影响这台电脑的请求。 */
    private static void allowAllTls(OkHttpClient.Builder builder) {
        try {
            final javax.net.ssl.TrustManager[] trustAll = new javax.net.ssl.TrustManager[]{
                    new javax.net.ssl.X509TrustManager() {
                        @Override
                        public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                            return new java.security.cert.X509Certificate[0];
                        }
                    },
            };
            javax.net.ssl.SSLContext sslContext = javax.net.ssl.SSLContext.getInstance("TLS");
            sslContext.init(null, trustAll, new java.security.SecureRandom());
            builder.sslSocketFactory(
                    sslContext.getSocketFactory(),
                    (javax.net.ssl.X509TrustManager) trustAll[0]);
            builder.hostnameVerifier((hostname, session) -> true);
        } catch (Exception ignored) {
            // 平台不支持时退回默认校验
        }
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
            return Computer.pretty(endpoints.get(activeIndex));
        }
        return endpoints.isEmpty() ? "" : Computer.pretty(endpoints.get(0));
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
    /**
     * 探测所有候选地址（每个地址同时试两种接口），按填写顺序选“最靠前的可达地址”。
     * 前面的地址还没测完之前不会先选后面的——这就是优先级；整体仍在几秒内完成。
     */
    public boolean connect() {
        if (endpoints.isEmpty()) {
            return false;
        }
        probeResults.clear();
        final int size = endpoints.size();
        final CountDownLatch allDone = new CountDownLatch(size);
        final Object lock = new Object();
        final boolean[] reachable = new boolean[size];
        final boolean[] done = new boolean[size];

        for (int i = 0; i < size; i++) {
            final int index = i;
            Thread thread = new Thread(() -> {
                try {
                    Probe probe = probe(endpoints.get(index));
                    synchronized (lock) {
                        probeResults.put(endpoints.get(index), probe.detail);
                        reachable[index] = probe.reachable;
                        done[index] = true;
                        lock.notifyAll();
                    }
                } finally {
                    allDone.countDown();
                }
            }, "dsh-probe-" + i);
            thread.setDaemon(true);
            thread.start();
        }

        int chosen = -1;
        long deadline = System.currentTimeMillis() + 8000;
        synchronized (lock) {
            while (true) {
                int firstReachable = -1;
                for (int i = 0; i < size; i++) {
                    if (reachable[i]) {
                        firstReachable = i;
                        break;
                    }
                }
                if (firstReachable >= 0) {
                    boolean earlierPending = false;
                    for (int j = 0; j < firstReachable; j++) {
                        if (!done[j]) {
                            earlierPending = true;
                            break;
                        }
                    }
                    if (!earlierPending) {
                        chosen = firstReachable;
                        break;
                    }
                } else if (allDone.getCount() == 0) {
                    break;
                }
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    lock.wait(Math.min(remaining, 100L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (chosen < 0) {
                for (int i = 0; i < size; i++) {
                    if (reachable[i]) {
                        chosen = i;
                        break;
                    }
                }
            }
        }

        activeIndex = chosen;
        if (chosen >= 0) {
            activeToken = tokenFor(chosen);
        }
        boolean connected = chosen >= 0;
        if (!connected) {
            for (String endpoint : endpoints) {
                probeResults.putIfAbsent(endpoint, "没有回应");
            }
        }
        return connected;
    }

    /** 一次探测的结论。reachable 为真表示网络能到（401 也算能到，只是没权限）。 */
    private static final class Probe {
        final boolean reachable;
        final String detail;

        Probe(boolean reachable, String detail) {
            this.reachable = reachable;
            this.detail = detail;
        }
    }

    /** 逐个地址的探测结论，给用户看的诊断信息。 */
    public String probeReport() {
        if (endpoints.isEmpty()) {
            return "还没有填写电脑地址";
        }
        StringBuilder report = new StringBuilder();
        boolean skipped = false;
        synchronized (probeResults) {
            for (String endpoint : endpoints) {
                String detail = probeResults.get(endpoint);
                if (detail == null) {
                    skipped = true;
                    continue;
                }
                report.append(endpoint).append(" —— ").append(detail).append('\n');
            }
        }
        if (skipped && isConnected()) {
            report.append("（已由 ").append(activeAddress()).append(" 响应，其余地址未再探测）");
        }
        String text = report.toString().trim();
        return text.isEmpty() ? "所有地址都没有回应" : text;
    }

    /** 有地址明确回了 401：说明网络通、配对码错。 */
    public boolean anyUnauthorized() {
        synchronized (probeResults) {
            for (String detail : probeResults.values()) {
                if (detail != null && detail.contains("401")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 探测一个地址：同时试中心 API（/api/v1）和直连桥接/中继（/v1）两种接口，
     * 哪个能通就用哪个，并把形态记下来给后续请求带对路径。
     */
    private Probe probe(final String endpoint) {
        final Probe[] bridgeHolder = new Probe[1];
        Thread bridgeThread = new Thread(() -> {
            bridgeHolder[0] = probePath(endpoint, "/v1/ping", "bridge");
        }, "dsh-probe-bridge");
        bridgeThread.setDaemon(true);
        bridgeThread.start();

        Probe hub = probePath(endpoint, "/api/v1/ping", "hub");
        try {
            bridgeThread.join(7000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Probe bridge = bridgeHolder[0];

        if (hub.reachable) {
            return hub;
        }
        if (bridge != null && bridge.reachable) {
            return bridge;
        }
        // 两种都不通：报信息量更大的那个（404 说明这多半是另一种接口的地址）
        if (bridge != null && !hub.detail.contains("HTTP 404")) {
            return hub;
        }
        return bridge != null ? bridge : hub;
    }

    private Probe probePath(String endpoint, String path, String mode) {
        String bearer = tokenFor(endpoints.indexOf(endpoint));
        Request request = new Request.Builder()
                .url(baseOf(endpoint) + path)
                .header("Authorization", "Bearer " + bearer)
                .build();
        try (Response response = probeClient.newCall(request).execute()) {
            if (response.isSuccessful()) {
                modes.put(endpoint, mode);
                return new Probe(true, "可用");
            }
            if (response.code() == 401) {
                // 网络是通的，只是配对码/令牌不对：仍然选它，让上层的 ping 报出真实原因
                modes.put(endpoint, mode);
                return new Probe(true, "连上了，但配对码不对（HTTP 401）");
            }
            if (response.code() == 403) {
                modes.put(endpoint, mode);
                return new Probe(true, "连上了，但电脑拒绝访问（HTTP 403）");
            }
            return new Probe(false, "连上了，但电脑返回 HTTP " + response.code());
        } catch (java.net.SocketTimeoutException e) {
            return new Probe(false, "超时：不在同一网络，或被防火墙拦住");
        } catch (java.net.UnknownHostException e) {
            return new Probe(false, "地址无法解析");
        } catch (java.net.ConnectException e) {
            return new Probe(false, "拒绝连接：电脑没开桥接，或端口不对");
        } catch (IOException e) {
            String message = e.getMessage();
            return new Probe(false, message == null || message.isEmpty() ? e.getClass().getSimpleName() : message);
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

    /** 电脑端的工作区列表。 */
    public List<Model.Workspace> workspaces() throws IOException, Failure {
        JSONObject root = execGet("workspaces");
        JSONArray arr = root.optJSONArray("workspaces");
        List<Model.Workspace> out = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                Model.Workspace workspace = new Model.Workspace();
                workspace.id = item.optString("id", "");
                workspace.title = item.optString("title", "");
                workspace.count = item.optInt("count", 0);
                out.add(workspace);
            }
        }
        return out;
    }

    /** 回答一批提问；answers 里每个问题一项，跳过的给空 selected。 */
    public void answer(String sessionId, List<org.json.JSONObject> answers) throws IOException, Failure {
        if (!isConnected() && !connect()) {
            throw new IOException("连不上电脑：所有地址都试过了");
        }
        JSONObject body = new JSONObject();
        try {
            JSONArray array = new JSONArray();
            for (JSONObject answer : answers) {
                array.put(answer);
            }
            body.put("answers", array);
        } catch (JSONException ignored) {
            // 不会发生
        }
        Request request = new Request.Builder()
                .url(baseUrl() + "sessions/" + encode(sessionId) + "/answer")
                .header("Authorization", "Bearer " + activeToken)
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        exec(request);
    }

    /** 组装一条回答：{id, selected[]}。 */
    public static JSONObject answerItem(String questionId, List<String> selected) {
        JSONObject item = new JSONObject();
        try {
            item.put("id", questionId);
            JSONArray array = new JSONArray();
            for (String value : selected) {
                array.put(value);
            }
            item.put("selected", array);
        } catch (JSONException ignored) {
            // 不会发生
        }
        return item;
    }

    /** 新建一个会话：下发指令并等电脑把新会话 id 交回来（最多约 20 秒）。 */
    public String createSession(String workspaceId) throws IOException, Failure {
        if (!isConnected() && !connect()) {
            throw new IOException("连不上服务器：所有地址都试过了");
        }
        JSONObject body = new JSONObject();
        try {
            if (workspaceId != null && !workspaceId.isEmpty()) {
                body.put("workspaceId", workspaceId);
            }
        } catch (JSONException ignored) {
            // 不会发生
        }
        Request request = new Request.Builder()
                .url(baseUrl() + "sessions")
                .header("Authorization", "Bearer " + activeToken)
                .post(RequestBody.create(body.toString(), JSON))
                .build();
        JSONObject result = exec(request);
        long commandId = result.optLong("commandId", 0L);
        if (commandId <= 0L) {
            String id = result.optString("id", "");
            if (!id.isEmpty()) {
                return id;
            }
            throw new IOException("服务器没有返回指令编号");
        }
        long deadline = System.currentTimeMillis() + 20000L;
        while (System.currentTimeMillis() < deadline) {
            JSONObject status = execGet("commands/" + commandId);
            String state = status.optString("state", "");
            if ("done".equals(state)) {
                JSONObject payload = status.optJSONObject("result");
                String id = payload == null ? "" : payload.optString("sessionId", "");
                if (id.isEmpty()) {
                    throw new IOException("电脑没有返回新会话的编号");
                }
                return id;
            }
            if ("failed".equals(state)) {
                String error = status.optString("error", "");
                throw new IOException(error.isEmpty() ? "电脑没能新建会话" : "电脑没能新建会话：" + error);
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("已取消");
            }
        }
        throw new IOException("电脑还没回应（它可能没开，或者没连上服务器）");
    }

    public void prompt(String sessionId, String text) throws IOException, Failure {
        prompt(sessionId, text, null);
    }

    /** 发指令，可同时带若干张图片。 */
    public void prompt(String sessionId, String text, List<Model.Image> images) throws IOException, Failure {
        if (!isConnected() && !connect()) {
            throw new IOException("连不上电脑：所有地址都试过了");
        }
        JSONObject body = new JSONObject();
        try {
            body.put("text", text == null ? "" : text);
            if (images != null && !images.isEmpty()) {
                JSONArray array = new JSONArray();
                for (Model.Image image : images) {
                    JSONObject item = new JSONObject();
                    item.put("name", image.name);
                    item.put("mediaType", image.mediaType);
                    item.put("data", image.data);
                    array.put(item);
                }
                body.put("images", array);
            }
        } catch (JSONException ignored) {
            // 不会发生
        }
        Request request = new Request.Builder()
                .url(baseUrl() + "sessions/" + encode(sessionId) + "/prompt")
                .header("Authorization", "Bearer " + activeToken)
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
                .header("Authorization", "Bearer " + activeToken)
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
        String endpoint = endpoints.get(index);
        String prefix = "hub".equals(modes.get(endpoint)) ? "/api/v1/" : "/v1/";
        return baseOf(endpoint) + prefix;
    }

    /** 第 index 个地址该用的令牌。 */
    private String tokenFor(int index) {
        if (index >= 0 && index < endpointTokens.size()) {
            String value = endpointTokens.get(index);
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return token;
    }

    /** 去掉末尾的斜杠，拼路径时不会出现双斜杠。 */
    private static String baseOf(String endpoint) {
        String value = httpBase(endpoint);
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** 老数据里可能只存了 host:port，没有协议头。 */
    private static String httpBase(String endpoint) {
        String value = endpoint == null ? "" : endpoint;
        if (value.startsWith("http://") || value.startsWith("https://")) {
            return value;
        }
        return "http://" + value;
    }

    private Request get(String path) {
        return new Request.Builder()
                .url(baseUrl() + path)
                .header("Authorization", "Bearer " + activeToken)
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
            return "配对码（令牌）不对，请在服务器上重新生成";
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
