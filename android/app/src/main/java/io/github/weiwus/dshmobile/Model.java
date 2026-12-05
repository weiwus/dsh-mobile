package io.github.weiwus.dshmobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 与电脑端桥接交换的数据结构。 */
public final class Model {

    private Model() {
    }

    public static final class Session {
        public String id = "";
        public String title = "";
        public String workspace = "";
        public String workspaceTitle = "";
        public String status = "idle";
        public String preview = "";
        public long updatedAt = 0L;
        public int pending = 0;

        public static Session from(JSONObject o) {
            Session s = new Session();
            s.id = o.optString("id", "");
            s.title = o.optString("title", "");
            s.workspace = o.optString("workspace", "");
            s.workspaceTitle = o.optString("workspaceTitle", "");
            s.status = o.optString("status", "idle");
            s.preview = o.optString("preview", "");
            s.updatedAt = o.optLong("updatedAt", 0L);
            s.pending = o.optInt("pending", 0);
            return s;
        }
    }

    public static final class Msg {
        /** user / assistant / tool / status */
        public String role = "assistant";
        public String text = "";
        public String tool = "";
        public String toolStatus = "";
        public long at = 0L;

        public static Msg from(JSONObject o) {
            Msg m = new Msg();
            m.role = o.optString("role", "assistant");
            m.text = o.optString("text", "");
            m.tool = o.optString("tool", "");
            m.toolStatus = o.optString("toolStatus", "");
            m.at = o.optLong("at", 0L);
            return m;
        }
    }

    public static final class Snapshot {
        public Session session = new Session();
        public List<Msg> messages = new ArrayList<>();
        public String cursor = "";

        public static Snapshot from(JSONObject o) {
            Snapshot s = new Snapshot();
            JSONObject session = o.optJSONObject("session");
            if (session != null) {
                s.session = Session.from(session);
            }
            JSONArray arr = o.optJSONArray("messages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item != null) {
                        s.messages.add(Msg.from(item));
                    }
                }
            }
            s.cursor = o.optString("cursor", "");
            return s;
        }
    }

    /** 电脑端 Platform 账户的剩余额度（充值 + 赠送）。 */
    public static final class Balance {
        public boolean ok;
        public String currency = "CNY";
        public String total = "";
        public String recharge = "";
        public String bonus = "";
        public String reason = "";

        public static Balance from(JSONObject o) {
            Balance b = new Balance();
            b.ok = o.optBoolean("ok", false);
            b.currency = o.optString("currency", "CNY");
            b.total = o.optString("total", "");
            b.recharge = o.optString("recharge", "");
            b.bonus = o.optString("bonus", "");
            b.reason = o.optString("reason", "");
            return b;
        }

        public String symbol() {
            return "USD".equals(currency) ? "$" : "¥";
        }
    }

    /** 电脑端的一个工作区。 */
    public static final class Workspace {
        public String id = "";
        public String title = "";
        public int count = 0;
    }

    public static final class Ping {
        public String name = "";
        public String version = "";
        public String machine = "";
        public int sessions = 0;

        public static Ping from(JSONObject o) {
            Ping p = new Ping();
            p.name = o.optString("name", "");
            p.version = o.optString("version", "");
            p.machine = o.optString("machine", "");
            p.sessions = o.optInt("sessions", 0);
            return p;
        }
    }
}
