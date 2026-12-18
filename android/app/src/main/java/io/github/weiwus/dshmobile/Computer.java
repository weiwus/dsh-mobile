package io.github.weiwus.dshmobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 一台被配对的电脑：名称 + 一组候选地址 + 配对码。 */
public final class Computer {

    public String name = "";
    public List<String> endpoints = new ArrayList<>();
    public String token = "";
    /** 与 endpoints 一一对应的令牌（直连配对码 / hub mobile 令牌可能不同）；为空表示全部用 token。 */
    public List<String> endpointTokens = new ArrayList<>();
    /** 允许自签证书（自建中继用）：仅对这台电脑生效。 */
    public boolean trustAll = false;

    public static Computer create(String name, List<String> endpoints, String token) {
        Computer computer = new Computer();
        computer.name = name == null ? "" : name.trim();
        computer.endpoints = new ArrayList<>(endpoints);
        computer.token = token == null ? "" : token.trim();
        return computer;
    }

    /** 第 index 个地址用哪个令牌；没有单独配置就用公用 token。 */
    public String tokenFor(int index) {
        if (index >= 0 && index < endpointTokens.size()) {
            String value = endpointTokens.get(index);
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return token;
    }

    public String displayName() {
        if (!name.isEmpty()) {
            return name;
        }
        return endpoints.isEmpty() ? "未命名电脑" : pretty(endpoints.get(0));
    }

    /** 用于界面显示：http 省略协议头与默认端口，https 保留协议头、省略 443。 */
    public static String pretty(String endpoint) {
        if (endpoint == null) {
            return "";
        }
        String value = endpoint;
        if (value.startsWith("http://")) {
            return value.substring(7);
        }
        if (value.startsWith("https://")) {
            String host = value.substring(8);
            return host.endsWith(":443") ? "https://" + host.substring(0, host.length() - 4) : value;
        }
        return value;
    }

    public JSONObject toJson() {
        JSONObject object = new JSONObject();
        try {
            object.put("name", name);
            object.put("token", token);
            object.put("trustAll", trustAll);
            JSONArray array = new JSONArray();
            for (String endpoint : endpoints) {
                array.put(endpoint);
            }
            object.put("endpoints", array);
            JSONArray tokenArray = new JSONArray();
            for (String value : endpointTokens) {
                tokenArray.put(value);
            }
            object.put("endpointTokens", tokenArray);
        } catch (JSONException ignored) {
            // 都是普通字符串，不会发生
        }
        return object;
    }

    public static Computer fromJson(JSONObject object) {
        Computer computer = new Computer();
        computer.name = object.optString("name", "");
        computer.token = object.optString("token", "");
        computer.trustAll = object.optBoolean("trustAll", false);
        JSONArray array = object.optJSONArray("endpoints");
        if (array != null) {
            for (int i = 0; i < array.length(); i++) {
                String endpoint = array.optString(i, "").trim();
                if (!endpoint.isEmpty()) {
                    computer.endpoints.add(endpoint);
                }
            }
        }
        JSONArray tokenArray = object.optJSONArray("endpointTokens");
        if (tokenArray != null) {
            for (int i = 0; i < tokenArray.length(); i++) {
                computer.endpointTokens.add(tokenArray.optString(i, "").trim());
            }
        }
        return computer;
    }
}
