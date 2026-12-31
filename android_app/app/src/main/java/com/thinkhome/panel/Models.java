package com.thinkhome.panel;

import org.json.JSONObject;

/** 设备（与固件 devJson 输出的字段一致） */
final class Dev {
    String t = "", n = "", rm = "", s = "", sw = "";
    int f, r, gw;
    boolean cc;
    double eb;

    static Dev from(JSONObject o) {
        Dev d = new Dev();
        if (o == null) return d;
        d.t = o.optString("t", "");
        d.n = o.optString("n", "");
        d.rm = o.optString("rm", "");
        d.s = o.optString("s", "");
        d.sw = o.optString("sw", "");
        d.f = o.optInt("f", 0);
        d.r = o.optInt("r", 0);
        d.gw = o.optInt("gw", 0);
        d.cc = o.optInt("cc", 0) == 1 || o.optBoolean("cc", false);
        d.eb = o.optDouble("eb", 0);
        return d;
    }

    Dev copy() {
        Dev d = new Dev();
        d.t = t; d.n = n; d.rm = rm; d.s = s; d.sw = sw;
        d.f = f; d.r = r; d.gw = gw; d.cc = cc; d.eb = eb;
        return d;
    }

    String label() { return n != null && !n.isEmpty() ? n : t; }
}

/** 网关（P8S / P9S / P8pro） */
final class Gw {
    String ip = "", n = "", cid = "";
    int i, hb, dev;
    boolean on;
}

/** 本地场景 */
final class Scene {
    int id, n;
    String name = "";
}

/** 已删除的离线设备（可恢复） */
final class Ign {
    int i;
    String t = "", n = "";
}

/** 场景录制状态 */
final class ScnInfo {
    boolean a;
    long left, seq;
    String res = "", name = "", m = "";
}

/** 总线终端模块（/api/state terms） */
final class Term {
    String t = "", n = "", v = "";
    int gw, hw, f, on;
    long phy, age;
}

/** 网关绑定表条目 */
final class Bind {
    String t = "";
    int k, g, ty, a1;
}

/** 网关扫描到的设备 */
final class GwFound {
    String ip = "", cid = "";
    int k;
}

/** 网关扫描进度 */
final class GwScan {
    boolean active, auto, done;
    int pct;
    final java.util.List<GwFound> found = new java.util.ArrayList<>();
}

/** 开关绑定学习状态 */
final class LrnInfo {
    boolean a;
    long left;
    String res = "", t = "", m = "";
}

/** OTA 状态 */
final class OtaInfo {
    boolean busy;
    int pct, err;
    String msg = "", ver = "", build = "";
}
