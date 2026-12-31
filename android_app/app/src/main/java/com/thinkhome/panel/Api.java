package com.thinkhome.panel;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** 直连 ESP32 网桥的 HTTP JSON 接口（与网页页面同一套 /api/*） */
final class Api {
    /** 不写死任何内网地址：首次启动由 MainActivity 自动扫描网桥或由用户填写 */
    static final String DEF = "";

    private volatile String base;

    Api(String base) { this.base = normalize(base); }

    /** 补全 http://、去掉末尾路径，只保留 scheme://host[:port] */
    static String normalize(String in) {
        if (in == null) return DEF;
        String u = in.trim();
        if (u.isEmpty()) return DEF;
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        int p = u.indexOf("://") + 3;
        int slash = u.indexOf('/', p);
        if (slash >= 0) u = u.substring(0, slash);
        if (u.length() <= p) return DEF;
        return u;
    }

    void setBase(String b) { base = normalize(b); }
    String base() { return base; }

    static final class Resp {
        boolean ok;
        JSONObject j;
        String err;
    }

    private Resp open(String path, String method, String contentType, byte[] body, boolean longRead) {
        Resp r = new Resp();
        HttpURLConnection c = null;
        try {
            URL url = new URL(base + path);
            c = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(2500);
            c.setReadTimeout(longRead ? 60000 : 4000);
            c.setUseCaches(false);
            c.setRequestProperty("Connection", "close");
            c.setRequestProperty("Cache-Control", "no-cache");
            c.setRequestProperty("Accept", "application/json");
            if (body != null) {
                c.setRequestMethod(method);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", contentType);
                c.setFixedLengthStreamingMode(body.length);
                OutputStream os = c.getOutputStream();
                os.write(body);
                os.flush();
                os.close();
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = "";
            if (in != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                text = new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
            try { r.j = new JSONObject(text); } catch (JSONException e) { r.j = null; }
            if (code >= 200 && code < 300 && r.j != null) {
                r.ok = true;
                if (r.j.has("ok") && r.j.optInt("ok", 1) == 0) {
                    r.ok = false;
                    r.err = r.j.optString("err", r.j.optString("msg", "设备返回失败"));
                }
            } else {
                r.ok = false;
                r.err = r.j != null ? r.j.optString("err", r.j.optString("msg", "HTTP " + code)) : ("HTTP " + code);
            }
        } catch (Exception e) {
            r.ok = false;
            r.err = e.getClass().getSimpleName();
        } finally {
            if (c != null) c.disconnect();
        }
        return r;
    }

    private Resp raw(String path, boolean longRead) {
        return open(path, "GET", null, null, longRead);
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    Resp state() { return raw("/api/state", true); }
    Resp dev(String t) { return raw("/api/dev?t=" + enc(t), false); }
    Resp set(String t, String m) { return raw("/api/set?topic=" + enc(t) + "&msg=" + enc(m), false); }
    Resp name(String t, String n) { return raw("/api/name?topic=" + enc(t) + "&name=" + enc(n), false); }
    Resp roomMove(String t, String r) { return raw("/api/room?topic=" + enc(t) + "&room=" + enc(r), false); }
    Resp roomAdd(String r) { return raw("/api/room?add=" + enc(r), false); }
    Resp roomDel(String r) { return raw("/api/room?del=" + enc(r), false); }
    Resp roomOp(String r, String op) { return raw("/api/roomop?room=" + enc(r) + "&op=" + enc(op), false); }
    Resp devDel(String t) { return raw("/api/devdel?act=del&topic=" + enc(t), false); }
    Resp devRestore(int i) { return raw("/api/devdel?act=restore&i=" + i, false); }
    Resp sceneRun(int id) { return raw("/api/scene?act=run&id=" + id, false); }
    Resp sceneDel(int id) { return raw("/api/scene?act=del&id=" + id, false); }
    Resp sceneStart(String name, int secs) { return raw("/api/scene?act=start&name=" + enc(name) + "&secs=" + secs, false); }
    Resp sceneStop() { return raw("/api/scene?act=stop", false); }
    Resp energy(String mode) { return raw("/api/energy?mode=" + enc(mode), false); }

    // 网关管理 / 扫描
    Resp gateway(String mode, String ip, String name) {
        String q = "/api/gateway?mode=" + enc(mode) + "&ip=" + enc(ip);
        if (name != null) q += "&name=" + enc(name);
        return raw(q, false);
    }
    Resp gwScan(boolean start) { return raw("/api/gwscan" + (start ? "?mode=start" : ""), true); }

    // 总线模块 / 开关绑定
    Resp scan() { return raw("/api/scan", true); }
    Resp term(String mode, String tid, String name) {
        String q = "/api/term?mode=" + enc(mode) + "&tid=" + enc(tid);
        if (name != null) q += "&name=" + enc(name);
        return raw(q, true);
    }
    Resp bindEasy(String topic) { return raw("/api/bind?mode=easy&topic=" + enc(topic), true); }
    Resp bindOp(String mode, String target, String ch, String panel, String key, String g, String gch) {
        return raw("/api/bind?mode=" + enc(mode) + "&target=" + enc(target) + "&ch=" + enc(ch)
                + "&panel=" + enc(panel) + "&key=" + enc(key) + "&g=" + enc(g) + "&gch=" + enc(gch), true);
    }

    // 系统
    Resp config(String ssid, String pass, String uid) {
        String body = "ssid=" + enc(ssid) + "&pass=" + enc(pass) + "&uid=" + enc(uid);
        return open("/api/config", "POST", "application/x-www-form-urlencoded; charset=utf-8",
                body.getBytes(StandardCharsets.UTF_8), true);
    }
    Resp wifiScan() { return raw("/api/wifiscan", true); }
    Resp apMode(String mode) { return raw("/api/apmode" + ("off".equals(mode) ? "?mode=off" : ""), false); }
    Resp otaUrl(String url) { return raw("/api/ota?url=" + enc(url), false); }
    Resp reboot() { return raw("/api/reboot", false); }
    Resp meter() { return raw("/api/meter", true); }

    /** multipart 上传固件（POST /api/ota） */
    Resp otaUpload(byte[] data, String filename) {
        String boundary = "----thwb" + Long.toHexString(System.nanoTime());
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(data.length + 512);
            String head = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + filename + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n";
            bo.write(head.getBytes(StandardCharsets.UTF_8));
            bo.write(data);
            bo.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            return open("/api/ota", "POST", "multipart/form-data; boundary=" + boundary, bo.toByteArray(), true);
        } catch (Exception e) {
            Resp r = new Resp();
            r.err = e.getClass().getSimpleName();
            return r;
        }
    }
}
