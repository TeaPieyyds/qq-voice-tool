package com.slk.voicehelper;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

/**
 * 调试中心：环形日志 + 本地 HTTP 调试服务。
 *
 * 日志只写两份：内存（最多 2000 条）、filesDir/logs/app.log（滚动 2MB）。
 * 服务只绑 127.0.0.1，端口从 18080 往上找，跳过常用端口。
 */
final class DebugHub {

    private static final int RING_MAX = 2000;
    private static final long FILE_MAX = 2L * 1024 * 1024;
    private static final int PORT_START = 18080;
    private static final int PORT_TRIES = 60;

    /** 常用端口，一律避开 */
    private static final int[] RESERVED = {
            80, 443, 1080, 3128, 3000, 3306, 5000, 5173, 5432,
            6379, 7001, 8000, 8008, 8080, 8081, 8443, 8888, 9000,
            9090, 9222, 10000, 27017
    };

    private static DebugHub inst;

    static synchronized DebugHub get(Context ctx) {
        if (inst == null) inst = new DebugHub(ctx.getApplicationContext());
        return inst;
    }

    /* ================= 字段 ================= */
    private final Context ctx;
    private final SharedPreferences prefs;
    private final LinkedList<String> ring = new LinkedList<>();
    private volatile File logFile;
    private volatile boolean enabled;

    private volatile ServerSocket ss;
    private volatile Thread serverThread;
    private volatile int port;

    private DebugHub(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        this.enabled = prefs.getBoolean("dbg", false);
        File dir = new File(ctx.getFilesDir(), "logs");
        try { if (!dir.exists()) dir.mkdirs(); } catch (Exception ignored) { }
        this.logFile = new File(dir, "app.log");
    }

    /* ================= 日志 ================= */
    boolean isEnabled() { return enabled; }
    int getPort() { return port; }

    /** 写一条日志。enabled 为 false 时直接丢弃，避免白白占内存。 */
    void log(String tag, String msg) {
        if (!enabled) return;
        String line = nowStr() + " | " + tag + " | " + (msg == null ? "" : msg);
        synchronized (ring) {
            ring.addLast(line);
            while (ring.size() > RING_MAX) ring.removeFirst();
        }
        appendFile(line);
    }

    private void appendFile(String line) {
        File f = logFile;
        if (f == null) return;
        try {
            if (f.exists() && f.length() > FILE_MAX) {
                // 超了就直接重写，不搞多文件轮转，够用
                FileOutputStream fo = new FileOutputStream(f, false);
                fo.write(("[\u65e5\u5fd7\u5df2\u56de\u7ed5\uff0c\u4e4b\u524d\u5185\u5bb9\u88ab\u8986\u76d6]\n").getBytes(StandardCharsets.UTF_8));
                fo.close();
            }
            FileOutputStream fo = new FileOutputStream(f, true);
            fo.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            fo.flush();
            fo.close();
        } catch (Exception ignored) { }
    }

    /** 取最近 n 条，可按 tag 过滤 */
    List<String> tail(int n, String filter) {
        List<String> out = new ArrayList<>();
        synchronized (ring) {
            int start = Math.max(0, ring.size() - Math.max(1, n));
            for (int i = start; i < ring.size(); i++) {
                String l = ring.get(i);
                if (filter == null || filter.isEmpty() || l.contains(filter)) out.add(l);
            }
        }
        return out;
    }

    void clear() {
        synchronized (ring) { ring.clear(); }
        File f = logFile;
        if (f != null) {
            try { new FileOutputStream(f, false).close(); } catch (Exception ignored) { }
        }
    }

    /* ================= 开关 ================= */
    void setEnabled(boolean on) {
        enabled = on;
        prefs.edit().putBoolean("dbg", on).apply();
        if (on) {
            log("Debug", "\u8c03\u8bd5\u5df2\u5f00\u542f");
            startServer();
        } else {
            log("Debug", "\u8c03\u8bd5\u5df2\u5173\u95ed");
            stopServer();
        }
    }

    /** 开机若是开着的，自动拉起服务 */
    void startIfEnabled() {
        if (enabled) startServer();
    }

    /* ================= HTTP 服务 ================= */
    private synchronized void startServer() {
        if (ss != null) return;
        ServerSocket s = bind();
        if (s == null) {
            log("Debug", "\u627e\u4e0d\u5230\u7a7a\u95f2\u7aef\u53e3\uff0c\u8c03\u8bd5\u670d\u52a1\u672a\u542f\u52a8");
            return;
        }
        ss = s;
        port = s.getLocalPort();
        prefs.edit().putInt("dbg_port", port).apply();
        log("Debug", "\u8c03\u8bd5\u670d\u52a1 127.0.0.1:" + port);

        Thread t = new Thread(() -> {
            while (ss != null) {
                try (Socket c = ss.accept()) {
                    handle(c);
                } catch (IOException e) {
                    if (ss != null) log("Debug", "accept: " + e);
                }
            }
        }, "debug-http");
        t.setDaemon(true);
        serverThread = t;
        t.start();
    }

    private synchronized void stopServer() {
        ServerSocket s = ss;
        ss = null;
        port = 0;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    /** 从 PORT_START 往上找，跳过保留端口；被占用就下一个 */
    private ServerSocket bind() {
        for (int i = 0; i < PORT_TRIES; i++) {
            int p = PORT_START + i;
            if (isReserved(p)) continue;
            try {
                return new ServerSocket(p, 8, InetAddress.getByName("127.0.0.1"));
            } catch (IOException ignored) {
                // 占用，试下一个
            }
        }
        return null;
    }

    private static boolean isReserved(int p) {
        for (int r : RESERVED) if (r == p) return true;
        return false;
    }

    private void handle(Socket c) {
        try {
            InputStream in = c.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String first = br.readLine();
            if (first == null) return;
            String[] parts = first.split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            String query = "";
            int q = path.indexOf('?');
            if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }

            if (path.equals("/log")) {
                int n = (int) num(query, "n", 200);
                String filter = param(query, "filter");
                StringBuilder b = new StringBuilder();
                for (String l : tail(n, filter)) b.append(l).append('\n');
                write(c.getOutputStream(), 200, "text/plain; charset=utf-8", b.toString());
                return;
            }
            if (path.equals("/log/clear")) {
                clear();
                write(c.getOutputStream(), 200, "text/plain; charset=utf-8", "cleared\n");
                return;
            }
            if (path.equals("/state")) {
                write(c.getOutputStream(), 200, "application/json; charset=utf-8", stateJson());
                return;
            }
            if (path.equals("/selftest")) {
                write(c.getOutputStream(), 200, "application/json; charset=utf-8", selfTest());
                return;
            }
            if (path.equals("/account")) {
                write(c.getOutputStream(), 200, "application/json; charset=utf-8", accountProbe());
                return;
            }
            if (path.equals("/") || path.isEmpty()) {
                write(c.getOutputStream(), 200, "text/plain; charset=utf-8",
                        "\u8bed\u97f3\u7403\u8c03\u8bd5\u670d\u52a1\n\n" +
                        "GET /log?n=200&filter=search\n" +
                        "GET /log/clear\n" +
                        "GET /state\n" +
                        "GET /selftest\n");
                return;
            }
            write(c.getOutputStream(), 404, "text/plain; charset=utf-8", "404\n");
        } catch (Exception e) {
            log("Debug", "handle: " + e);
        }
    }

    /** 自检：搜索跑一遍，把每步耗时和结果回出来 */
    private String selfTest() {
        StringBuilder b = new StringBuilder("{");
        long t0 = System.currentTimeMillis();
        try {
            MusicApi api = new MusicApi(m -> log("MusicApi", m));
            List<MusicApi.Song> list = api.search("\u9b3c\u755c", 0, 3);
            long t1 = System.currentTimeMillis();
            b.append("\"searchCount\":").append(list.size()).append(',');
            b.append("\"searchMs\":").append(t1 - t0).append(',');
            if (!list.isEmpty()) {
                MusicApi.Song s = list.get(0);
                b.append("\"firstSong\":\"").append(escJson(s.name)).append("\",");
                String url = api.resolveUrl(s.id);
                long t2 = System.currentTimeMillis();
                b.append("\"resolveMs\":").append(t2 - t1).append(',');
                b.append("\"hasUrl\":").append(url != null).append(',');
                if (url != null) {
                    byte[] data = api.download(url);
                    long t3 = System.currentTimeMillis();
                    b.append("\"downloadBytes\":").append(data.length).append(',');
                    b.append("\"downloadMs\":").append(t3 - t2).append(',');
                }
            }
            b.append("\"ok\":true");
        } catch (Exception e) {
            b.append("\"ok\":false,\"error\":\"").append(escJson(e.toString())).append("\"");
        }
        b.append("}");
        return b.toString();
    }

    private String stateJson() {
        StringBuilder b = new StringBuilder("{");
        b.append("\"version\":\"").append(escJson(versionName())).append("\",");
        b.append("\"port\":").append(port).append(',');
        b.append("\"enabled\":").append(enabled).append(',');
        b.append("\"logCount\":").append(ring.size()).append(',');
        b.append("\"logFile\":\"").append(escJson(logFile == null ? "" : logFile.getAbsolutePath())).append("\"");
        b.append("}");
        return b.toString();
    }

    /** 调试：查当前登录账号 + VIP 状态。 */
    private String accountProbe() {
        try {
            MusicApi api = new MusicApi(m -> log("MusicApi", m));
            String mu = prefs_get("mu_cookie");
            if (mu == null || mu.isEmpty()) return "{\"loggedIn\":false}";
            api.setMusicU(mu);
            String raw = api.accountRaw();
            String info = api.accountInfo();
            return "{\"loggedIn\":true,\"info\":" + (info == null ? "null" : info)
                    + ",\"raw\":" + (raw == null ? "null" : raw) + "}";
        } catch (Exception e) {
            return "{\"error\":\"" + escJson(String.valueOf(e)) + "\"}";
        }
    }

    private String prefs_get(String key) {
        try {
            return ctx.getSharedPreferences("cfg", android.content.Context.MODE_PRIVATE)
                    .getString(key, "");
        } catch (Exception e) {
            return "";
        }
    }

    private String versionName() {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) { return "?"; }
    }

    private static String escJson(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r");
    }

    private static long num(String query, String key, long def) {
        String v = param(query, key);
        if (v.isEmpty()) return def;
        try { return Long.parseLong(v); } catch (Exception e) { return def; }
    }

    private static String param(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String kv : query.split("&")) {
            int i = kv.indexOf('=');
            String k = i >= 0 ? kv.substring(0, i) : kv;
            if (!k.equals(key)) continue;
            String v = i >= 0 ? kv.substring(i + 1) : "";
            try { return URLDecoder.decode(v, "UTF-8"); } catch (Exception e) { return v; }
        }
        return "";
    }

    private static void write(OutputStream os, int code, String type, String body) {
        try {
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "Not Found") + "\r\n"
                    + "Content-Type: " + type + "\r\n"
                    + "Content-Length: " + data.length + "\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Connection: close\r\n\r\n";
            os.write(head.getBytes(StandardCharsets.UTF_8));
            os.write(data);
            os.flush();
        } catch (IOException ignored) { }
    }

    private static String nowStr() {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US);
        return f.format(new java.util.Date());
    }
}
