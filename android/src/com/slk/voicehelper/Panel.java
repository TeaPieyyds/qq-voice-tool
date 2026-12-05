package com.slk.voicehelper;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import rikka.shizuku.Shizuku;

/**
 * 面板窗口：和悬浮球一样的 overlay 窗口（不是 Activity）。
 *
 * 结构：
 *   WindowManager(APPLICATION_OVERLAY)
 *     └ FrameLayout  ← 卡片
 *         ├ LinearLayout 顶栏（HTML 画的）…… 其实整块都是 WebView
 *         └ WebView      ← 全部 UI
 *
 * 拖动和缩放由顶部 dragBar / 右下角 手势区处理，都在 WebView 里用 JS 派发。
 */
final class Panel {

    static final String TAG = "QQVoicePanel";

    static final String[] QQ_ROOTS = {
            "/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ",
            "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ",
            "/storage/emulated/999/Android/data/com.tencent.mobileqq/Tencent/MobileQQ",
            "/sdcard/Android/data/com.tencent.mobileqqi/Tencent/MobileQQ",
            "/sdcard/Android/data/com.tencent.qqlite/Tencent/MobileQQ",
    };
    static final String BACKUP_ROOT = "/sdcard/Download/QQ语音备份";

    static final int MIN_W_DP = 240;
    static final int MIN_H_DP = 200;
    static final int DEF_W_DP = 340;
    static final int DEF_H_DP = 420;

    private final FloatService svc;
    private final Context ctx;
    private final WindowManager wm;
    private final SharedPreferences prefs;

    private FrameLayout card;
    private WebView web;
    private WindowManager.LayoutParams lp;
    private boolean shown;

    int screenW, screenH;
    int cardW, cardH;

    LocalServer server;
    String pttDir;
    String uin;
    String cfgUin = "", cfgDir = "";

    final Map<String, Double> durCache = new HashMap<>();
    final java.util.Set<String> deadRoots = new java.util.HashSet<>();

    Panel(FloatService svc) {
        this.svc = svc;
        this.ctx = svc.getApplicationContext();
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        this.prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE);
        cfgUin = prefs.getString("uin", "");
        cfgDir = prefs.getString("dir", "");
        cardW = prefs.getInt("w", 0);
        cardH = prefs.getInt("h", 0);
    }

    /* ================= 显示 / 隐藏 ================= */

    boolean isShown() { return shown; }

    void toggle() { if (shown) hide(); else show(); }

    void show() {
        if (shown) return;

        if (card == null) build();

        if (lp == null || !shown) {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            screenW = dm.widthPixels;
            screenH = dm.heightPixels;

            int w = cardW > 0 ? cardW : Math.min(dp(DEF_W_DP), screenW - dp(24));
            int h = cardH > 0 ? cardH : Math.min(dp(DEF_H_DP), (int) (screenH * 0.7));
            clampSize(w, h);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;

            lp = new WindowManager.LayoutParams(w, h, type, BASE_FLAGS, PixelFormat.TRANSLUCENT);
            // 软键盘：输入时需要 adjustResize，否则搜索框被键盘盖住
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED;
            // 关键：用 TOP|START + 绝对 x/y，而不是 CENTER
            // CENTER 会让缩放时原点漂移，导致越拉越小
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = prefs.getInt("x", dp(12));
            lp.y = prefs.getInt("y", dp(120));
            clampPos();
        }

        try {
            wm.addView(card, lp);
            shown = true;
            Log.i(TAG, "面板已显示 " + lp.width + "x" + lp.height + " @ " + lp.x + "," + lp.y);
            dlog("Panel", "显示 " + lp.width + "x" + lp.height + " @ " + lp.x + "," + lp.y);
            pushState();
            drainPending();
        } catch (Exception e) {
            Log.e(TAG, "addView 失败", e);
            Toast.makeText(ctx, "面板打不开：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    void hide() {
        if (!shown || card == null) return;
        try { wm.removeView(card); } catch (Exception ignored) { }
        shown = false;
        saveGeom();
        Log.i(TAG, "面板已隐藏");
    }

    void destroy() {
        /* 销毁前尽量把 WebView 里的 MUSIC_U 同步回 prefs，避免丢登录 */
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            String ck = cm.getCookie("https://music.163.com");
            if (ck != null && ck.contains("MUSIC_U=")) {
                for (String part : ck.split(";")) {
                    String t = part.trim();
                    if (t.startsWith("MUSIC_U=")) {
                        String v = t.substring("MUSIC_U=".length()).trim();
                        if (!v.isEmpty() && !v.equals("undefined") && !v.equals(prefs.getString("mu_cookie", ""))) {
                            prefs.edit().putString("mu_cookie", v).commit();
                            dlog("QrLogin", "destroy 前同步 cookie");
                        }
                    }
                }
            }
        } catch (Exception ignored) { }
        hide();
        if (server != null) { server.stopServer(); server = null; }
        if (web != null) {
            try { web.destroy(); } catch (Exception ignored) { }
            web = null;
        }
        card = null;
    }

    /* ================= 构建 ================= */

    private void build() {
        card = new FrameLayout(ctx);
        card.setBackgroundColor(Color.TRANSPARENT);

        /* 把已登录的 MUSIC_U 注入 CookieManager：
           面板关闭时 WebView 被 destroy，cookie 会丢；重建时补回来 */
        try {
            String mu = prefs.getString("mu_cookie", "");
            if (mu != null && !mu.isEmpty()) {
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setCookie("https://music.163.com", "MUSIC_U=" + mu + "; path=/");
                cm.setCookie(".music.163.com", "MUSIC_U=" + mu + "; path=/");
                cm.flush();
            }
        } catch (Exception ignored) { }

        web = new WebView(ctx);
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);      // 音频走 /picked 同源路由，不需要 content://
        /* 桌面 UA：网易云登录页只有桌面版才会渲染扫码二维码，移动 UA 会跳 H5 */
        s.setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");

        s.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest req) {
                /* 主框架只允许留在本地服务；子框架（iframe=登录页）放行 */
                if (!req.isForMainFrame()) return false;
                String u = req.getUrl() == null ? "" : req.getUrl().toString();
                if (u.startsWith("http://127.0.0.1")) return false;
                /* 主框架跑到外站（网易云登录页被顶层跳转）——用系统浏览器兜底不友好，直接拦下 */
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView v, String u, String m, android.webkit.JsResult r) {
                Toast.makeText(ctx, m, Toast.LENGTH_LONG).show();
                r.confirm();
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView v, String u, String m, android.webkit.JsResult r) {
                r.confirm();
                return true;
            }
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage cm) {
                if (cm != null) {
                    dlog("JS", cm.messageLevel() + " " + cm.message()
                            + " (" + cm.sourceId() + ":" + cm.lineNumber() + ")");
                }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Native");

        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        card.addView(web, flp);

        // 原生拖拽条：只用屏幕绝对坐标，不受窗口移动影响（不走 JS，避免漂移）
        View dragBar = new View(ctx);
        dragBar.setBackgroundColor(Color.TRANSPARENT);
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(22));
        dlp.gravity = Gravity.TOP;
        dragBar.setLayoutParams(dlp);
        dragBar.setOnTouchListener(this::onDragTouch);
        card.addView(dragBar);

        // 原生缩放手柄：右下角
        View grip = new View(ctx);
        grip.setBackgroundColor(Color.TRANSPARENT);
        FrameLayout.LayoutParams glp = new FrameLayout.LayoutParams(dp(28), dp(28));
        glp.gravity = Gravity.BOTTOM | Gravity.END;
        grip.setLayoutParams(glp);
        grip.setOnTouchListener(this::onGripTouch);
        card.addView(grip);

        // 不做「点外面关窗」：选文件时系统选择器会让 overlay 收到 ACTION_OUTSIDE，
        // 一关就选不到文件了。关窗统一由顶栏 X 按钮负责。

        try {
            if (server == null) {
                server = new LocalServer(ctx.getAssets(), m -> Log.w(TAG, m));
                // 音频落盘到私有目录：历史条目重启后还能读回来
                server.setAudioDir(new java.io.File(ctx.getFilesDir(), "audio"));
                int port = server.startServer();
                web.loadUrl("http://127.0.0.1:" + port + "/index.html");
                Log.i(TAG, "本地服务 127.0.0.1:" + port);
            }
        } catch (Exception e) {
            Log.e(TAG, "server", e);
        }
    }

    /* ================= 尺寸 / 位置 ================= */

    private void clampSize(int w, int h) {
        if (w < dp(MIN_W_DP)) w = dp(MIN_W_DP);
        if (h < dp(MIN_H_DP)) h = dp(MIN_H_DP);
        if (screenW > 0 && w > screenW) w = screenW;
        if (screenH > 0 && h > screenH) h = screenH;
        cardW = w; cardH = h;
    }

    private void clampPos() {
        if (lp == null) return;
        if (lp.x < 0) lp.x = 0;
        if (lp.y < 0) lp.y = 0;
        if (screenW > 0 && lp.x + lp.width > screenW) lp.x = screenW - lp.width;
        if (screenH > 0 && lp.y + lp.height > screenH) lp.y = screenH - lp.height;
        if (lp.x < 0) lp.x = 0;
        if (lp.y < 0) lp.y = 0;
    }

    /* ---- 原生拖拽：只用 getRawX/getRawY（屏幕绝对坐标） ---- */
    private float dragDownRawX, dragDownRawY;
    private int dragDownLpX, dragDownLpY;

    private boolean onDragTouch(View v, MotionEvent e) {
        if (lp == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragDownRawX = e.getRawX();
                dragDownRawY = e.getRawY();
                dragDownLpX = lp.x;
                dragDownLpY = lp.y;
                return true;

            case MotionEvent.ACTION_MOVE: {
                // 关键：以「按下时的窗口位置」为基准 + 屏幕绝对位移
                // 不用 e.getX()（那是相对本 View 的，窗口一移动就漂）
                float dx = e.getRawX() - dragDownRawX;
                float dy = e.getRawY() - dragDownRawY;
                lp.x = dragDownLpX + Math.round(dx);
                lp.y = dragDownLpY + Math.round(dy);
                clampPos();
                try { wm.updateViewLayout(card, lp); } catch (Exception ignored) { }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                saveGeom();
                return true;
        }
        return false;
    }

    /* ---- 原生缩放：同样用绝对坐标 + 基准尺寸 ---- */
    private float gripDownRawX, gripDownRawY;
    private int gripDownW, gripDownH;

    private boolean onGripTouch(View v, MotionEvent e) {
        if (lp == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                gripDownRawX = e.getRawX();
                gripDownRawY = e.getRawY();
                gripDownW = lp.width;
                gripDownH = lp.height;
                return true;

            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - gripDownRawX;
                float dy = e.getRawY() - gripDownRawY;
                int w = gripDownW + Math.round(dx);
                int h = gripDownH + Math.round(dy);
                clampSize(w, h);
                lp.width = cardW;
                lp.height = cardH;
                clampPos();
                try { wm.updateViewLayout(card, lp); } catch (Exception ignored) { }
                return true;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                saveGeom();
                return true;
        }
        return false;
    }

    /** 拖动窗口（顶部条调用），传的是像素增量 */
    void moveBy(int dx, int dy) {
        if (lp == null || !shown) return;
        lp.x += dx;
        lp.y += dy;
        clampPos();
        try { wm.updateViewLayout(card, lp); } catch (Exception ignored) { }
    }

    /** 缩放（右下角调用），传的是像素增量，相对按下时的快照 */
    void resizeTo(int w, int h) {
        if (lp == null || !shown) return;
        clampSize(w, h);
        lp.width = cardW;
        lp.height = cardH;
        clampPos();
        try { wm.updateViewLayout(card, lp); } catch (Exception ignored) { }
    }

    /** 把 PickActivity 暂存的音频取过来（Activity/Service 时序错开时兜底） */
    void drainPending() {
        byte[] b = PickActivity.pendingBytes;
        String n = PickActivity.pendingName;
        if (b != null && b.length > 0) {
            PickActivity.pendingBytes = null;
            PickActivity.pendingName = null;
            Log.i(TAG, "取到暂存音频 " + n + " " + b.length + " 字节");
            setPicked(b, n);
        }
    }

    /** PickActivity 选完文件后调这里 */
    void setPicked(byte[] bytes, String name) {
        if (server == null) {
            Log.w(TAG, "server 未启动，丢弃音频");
            return;
        }
        server.setPicked(bytes, name);
        if (web != null) {
            final String js = "window.onAudioPicked && window.onAudioPicked("
                    + jsStr(name) + "," + bytes.length + ")";
            web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
        }
    }

    void saveGeom() {
        if (lp == null) return;
        prefs.edit()
                .putInt("w", lp.width)
                .putInt("h", lp.height)
                .putInt("x", lp.x)
                .putInt("y", lp.y)
                .apply();
        cardW = lp.width;
        cardH = lp.height;
    }

    private void pushState() {
        if (web == null) return;
        final String js = "window.onPanelState && window.onPanelState("
                + lp.width + "," + lp.height + ")";
        web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
    }

    /* ================= 窗口焦点 =================
       面板平时 NOT_FOCUSABLE，不抢 QQ 的输入；
       搜索时临时去掉，否则 WebView 拿不到键盘。 */
    private static final int BASE_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

    private static final int FOCUS_FLAGS =
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;

    /** 切换面板能不能拿键盘 */
    void setInputFocus(boolean focus) {
        if (lp == null || !shown || card == null) return;
        lp.flags = focus ? FOCUS_FLAGS : BASE_FLAGS;
        try { wm.updateViewLayout(card, lp); } catch (Exception e) {
            Log.w(TAG, "setInputFocus " + e);
        }
        if (!focus && web != null) {
            // 收回焦点时顺手隐藏键盘
            svc.runOnUi(() -> {
                try {
                    android.view.inputmethod.InputMethodManager imm =
                            (android.view.inputmethod.InputMethodManager)
                                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null && web != null) imm.hideSoftInputFromWindow(web.getWindowToken(), 0);
                } catch (Exception ignored) { }
            });
        }
    }

    int dp(int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    /* ================= Shizuku / 目录 ================= */

    boolean shizukuReady() {
        try {
            return Shizuku.pingBinder()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return false; }
    }

    void resolveFromPath(String p) {
        p = p.trim();
        if (p.isEmpty()) return;
        if (p.startsWith("primary:")) p = p.substring(8);
        if (!p.startsWith("/")) p = "/sdcard/" + p;
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        String[] cands = { p, p + "/ptt" };
        for (String c : cands) {
            if (!Sh.execSafe("ls " + c + "/*.slk 2>/dev/null | head -1").isEmpty()) {
                pttDir = c; uin = guessUin(c); return;
            }
            String latest = Sh.execSafe("ls -1t " + c + "/*/*.slk 2>/dev/null | head -1");
            if (latest.isEmpty()) {
                latest = Sh.execSafe("find " + c + " -type f -name '*.slk' 2>/dev/null | head -1");
            }
            if (!latest.isEmpty()) {
                String line = latest.split("\n")[0].trim();
                pttDir = line.substring(0, line.lastIndexOf('/'));
                uin = guessUin(pttDir);
                return;
            }
        }
    }

    static String guessUin(String path) {
        for (String seg : path.split("/")) {
            if (seg.matches("\\d{4,12}")) return seg;
        }
        return "";
    }

    void resolveDir() {
        if (pttDir != null) return;
        if (cfgDir != null && !cfgDir.isEmpty()) {
            resolveFromPath(cfgDir);
            if (pttDir != null) return;
        }
        long bestT = -1;
        String bestDir = null, bestUin = null;
        for (String root : QQ_ROOTS) {
            if (deadRoots.contains(root)) continue;
            String ls = Sh.execSafe("ls -1 " + root + " 2>/dev/null");
            if (ls.isEmpty()) { deadRoots.add(root); continue; }
            for (String u : ls.split("\n")) {
                u = u.trim();
                if (!u.matches("\\d{4,12}")) continue;
                if (cfgUin != null && !cfgUin.isEmpty() && !u.equals(cfgUin)) continue;
                String ptt = root + "/" + u + "/ptt";
                if (Sh.execSafe("ls -d " + ptt + " 2>/dev/null").isEmpty()) continue;
                String latest = Sh.execSafe("ls -1t " + ptt + "/*/*/*.slk 2>/dev/null | head -1");
                if (latest.isEmpty()) {
                    latest = Sh.execSafe("find " + ptt + " -type f -name '*.slk' 2>/dev/null | head -1");
                }
                if (latest.isEmpty()) continue;
                latest = latest.split("\n")[0].trim();
                String ts = Sh.execSafe("stat -c %Y '" + latest + "' 2>/dev/null").replaceAll("[^0-9]", "");
                long t = 0;
                try { if (!ts.isEmpty()) t = Long.parseLong(ts); } catch (Exception ignored) { }
                if (t > bestT) {
                    bestT = t;
                    bestDir = latest.substring(0, latest.lastIndexOf('/'));
                    bestUin = u;
                }
            }
        }
        pttDir = bestDir;
        uin = bestUin;
    }

    double durationOf(String path, long size) {
        String key = path + "|" + size;
        if (durCache.containsKey(key)) return durCache.get(key);
        double sec = -1;
        try {
            byte[] d = Sh.read(path);
            if (d.length > 10 && d[0] == 0x02
                    && new String(d, 1, 9, "ISO-8859-1").equals("#!SILK_V3")) {
                int i = 10, frames = 0;
                while (i + 2 <= d.length) {
                    int n = (d[i] & 0xff) | ((d[i + 1] & 0xff) << 8);
                    i += 2;
                    if (n == 0 || n == 0xffff || i + n > d.length) break;
                    frames++; i += n;
                }
                if (frames > 0) sec = frames * 0.02;
            }
        } catch (Exception e) {
            Log.w(TAG, "dur " + e);
        }
        durCache.put(key, sec);
        return sec;
    }

    /* ================= JS 桥 ================= */

    /* 避开转义字符 */
    private static final String Q   = String.valueOf((char) 34);
    private static final String QS  = String.valueOf((char) 92) + String.valueOf((char) 34);
    private static final String BS2 = String.valueOf((char) 92) + String.valueOf((char) 92);
    private static final String NLS = String.valueOf((char) 92) + String.valueOf((char) 110);
    private static final String CRS = String.valueOf((char) 92) + String.valueOf((char) 114);
    private static final char   NL  = 10;
    private static final char   CR  = 13;

    static String jsStr(String s) {
        if (s == null) return Q + Q;
        StringBuilder b = new StringBuilder();
        b.append(Q);
        for (char c : s.toCharArray()) {
            if (c == 34) b.append(QS);
            else if (c == 92) b.append(BS2);
            else if (c == NL) b.append(NLS);
            else if (c == CR) b.append(CRS);
            else b.append(c);
        }
        return b.append(Q).toString();
    }

    class Bridge {

        @JavascriptInterface
        public String status() {
            boolean up = false, perm = false;
            try {
                up = Shizuku.pingBinder();
                perm = up && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            } catch (Throwable ignored) { }
            if (perm) resolveDir();
            String dir = pttDir == null ? "" : pttDir;
            String shownDir = dir.isEmpty() ? "" : dir.substring(dir.lastIndexOf("/ptt/") + 5);
            return "{" + Q + "shizuku" + Q + ":" + up
                    + "," + Q + "perm" + Q + ":" + perm
                    + "," + Q + "uin" + Q + ":" + Q + esc(uin == null ? "" : uin) + Q
                    + "," + Q + "dir" + Q + ":" + Q + esc(shownDir) + Q
                    + "}";
        }

        /* ---------- SILK 缓存：跳过最耗时的编码 ---------- */
        private java.io.File silkDir() {
            java.io.File d = new java.io.File(ctx.getFilesDir(), "silk");
            if (!d.exists()) d.mkdirs();
            return d;
        }
        private String silkKey(String name) {
            try {
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
                byte[] h = md.digest(String.valueOf(name).getBytes("UTF-8"));
                StringBuilder b = new StringBuilder();
                for (byte x : h) b.append(String.format("%02x", x));
                return b.toString();
            } catch (Exception e) {
                return String.valueOf(name.hashCode());
            }
        }

        /** 读缓存：返回 base64(SILK)，没有则返回空串 */
        @JavascriptInterface
        public String silkLoad(String name) {
            try {
                java.io.File f = new java.io.File(silkDir(), silkKey(name) + ".silk");
                if (!f.exists() || f.length() <= 0) return "";
                java.io.FileInputStream is = new java.io.FileInputStream(f);
                byte[] buf = new byte[(int) f.length()];
                int off = 0, r;
                while (off < buf.length && (r = is.read(buf, off, buf.length - off)) > 0) off += r;
                is.close();
                android.util.Log.i(TAG, "silkLoad 命中 " + name + " " + off + "B");
                return android.util.Base64.encodeToString(buf, android.util.Base64.NO_WRAP);
            } catch (Exception e) {
                android.util.Log.w(TAG, "silkLoad " + e);
                return "";
            }
        }

        /** 写缓存：b64 为 SILK 的 base64 */
        @JavascriptInterface
        public void silkSave(String name, String b64) {
            try {
                byte[] raw = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
                java.io.File f = new java.io.File(silkDir(), silkKey(name) + ".silk");
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                fo.write(raw);
                fo.flush();
                fo.close();
                android.util.Log.i(TAG, "silkSave " + name + " " + raw.length + "B");
            } catch (Exception e) {
                android.util.Log.w(TAG, "silkSave " + e);
            }
        }

        /** 清空所有 SILK 缓存 */
        @JavascriptInterface
        public void silkClear() {
            try {
                java.io.File[] fs = silkDir().listFiles();
                if (fs != null) for (java.io.File f : fs) f.delete();
                android.util.Log.i(TAG, "silkClear 完成");
            } catch (Exception e) {
                android.util.Log.w(TAG, "silkClear " + e);
            }
        }

        @JavascriptInterface
        public void requestPerm() {
            svc.runOnUi(() -> {
                try {
                    if (!Shizuku.pingBinder()) {
                        Toast.makeText(ctx, "Shizuku 服务没在运行", Toast.LENGTH_LONG).show();
                        return;
                    }
                    Shizuku.requestPermission(0);
                } catch (Throwable t) {
                    Toast.makeText(ctx, "请求失败：" + t, Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public String list() {
            if (!shizukuReady()) return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "未授权" + Q + "}";
            pttDir = null; uin = null;
            resolveDir();
            if (pttDir == null) {
                return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "没找到 QQ 语音目录" + Q + "}";
            }
            String pttRoot = pttDir.contains("/ptt/")
                    ? pttDir.substring(0, pttDir.indexOf("/ptt/") + 4)
                    : pttDir;
            try {
                String[] globs = {
                        pttRoot + "/*/*/*.slk",
                        pttRoot + "/*/*.slk",
                        pttRoot + "/*.slk",
                };
                List<String[]> rows = new ArrayList<>();
                for (String g : globs) {
                    String out = Sh.exec("for f in " + g + "; do stat -c '%n|%s|%Y' \"" + "$f" + "\" 2>/dev/null; done");
                    for (String line : out.split("\n")) {
                        String[] p = line.trim().split("\\|");
                        if (p.length < 3) continue;
                        if (!p[0].endsWith(".slk")) continue;
                        rows.add(p);
                    }
                    if (!rows.isEmpty()) break;
                }
                rows.sort((a, b) -> {
                    long ta = 0, tb = 0;
                    try { ta = Long.parseLong(a[2].trim()); } catch (Exception ignored) { }
                    try { tb = Long.parseLong(b[2].trim()); } catch (Exception ignored) { }
                    return Long.compare(tb, ta);
                });

                StringBuilder sb = new StringBuilder();
                sb.append("{").append(Q).append("ok").append(Q).append(":true,")
                        .append(Q).append("dir").append(Q).append(":").append(Q).append(esc(pttDir)).append(Q)
                        .append(",").append(Q).append("files").append(Q).append(":[");
                int shownCount = 0;
                for (String[] r : rows) {
                    String path = r[0];
                    int sl = path.lastIndexOf('/');
                    String name = path.substring(sl + 1);
                    String dir = path.substring(0, sl);
                    long size = 0;
                    try { size = Long.parseLong(r[1].trim()); } catch (Exception ignored) { }
                    double dur = shownCount < 4 ? durationOf(path, size) : -1;
                    if (shownCount > 0) sb.append(",");
                    sb.append("{").append(Q).append("name").append(Q).append(":").append(Q).append(esc(name)).append(Q)
                            .append(",").append(Q).append("dir").append(Q).append(":").append(Q).append(esc(dir)).append(Q)
                            .append(",").append(Q).append("size").append(Q).append(":").append(size)
                            .append(",").append(Q).append("dur").append(Q).append(":").append(dur)
                            .append("}");
                    shownCount++;
                    if (shownCount >= 6) break;
                }
                sb.append("]}");
                return sb.toString();
            } catch (Exception e) {
                return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + esc(String.valueOf(e)) + Q + "}";
            }
        }

        @JavascriptInterface
        public String save(String name, String dir, String b64, boolean backup) {
            if (!shizukuReady()) return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "未授权" + Q + "}";
            resolveDir();
            if (pttDir == null) return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "目录未就绪" + Q + "}";
            if (name == null || !name.endsWith(".slk") || name.contains("/") || name.contains("..")) {
                return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "文件名不合法" + Q + "}";
            }
            boolean okDir = dir != null && dir.startsWith("/") && !dir.contains("..")
                    && (dir.contains("/ptt/") || dir.endsWith("/ptt"));
            if (!okDir) return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "目标目录不合法" + Q + "}";
            try {
                byte[] data = Base64.getDecoder().decode(b64);
                String target = dir + "/" + name;
                String backupPath = "";
                if (backup) {
                    String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
                    String bkDir = BACKUP_ROOT + "/" + stamp;
                    Sh.exec("mkdir -p '" + bkDir + "' && cp -f '" + target + "' '" + bkDir + "/" + name + "' 2>/dev/null");
                    backupPath = bkDir + "/" + name;
                }
                String err = Sh.exec("cat > '" + target + "'", data);
                if (!err.isEmpty()) return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + esc(err) + Q + "}";
                String sizeOut = Sh.exec("wc -c < '" + target + "'").trim();
                long real = Long.parseLong(sizeOut.replaceAll("[^0-9]", ""));
                if (real != data.length) {
                    return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + "写入后大小不一致" + Q + "}";
                }
                durCache.clear();
                return "{" + Q + "ok" + Q + ":true," + Q + "size" + Q + ":" + real
                        + "," + Q + "backup" + Q + ":" + Q + esc(backupPath) + Q + "}";
            } catch (Exception e) {
                return "{" + Q + "ok" + Q + ":false," + Q + "error" + Q + ":" + Q + esc(String.valueOf(e)) + Q + "}";
            }
        }

        /* ---------- 持久化：用 SharedPreferences，不靠 localStorage ----------
           localStorage 按 origin 存，本地服务端口每次重启都变，origin 一变数据全没。 */

        @JavascriptInterface
        public String loadState() {
            String searchRaw = prefs.getString("search_hist", "[]");
            String out = "{" + Q + "pick" + Q + ":" + Q + esc(prefs.getString("pick", "")) + Q
                    + "," + Q + "hist" + Q + ":" + Q + esc(prefs.getString("hist", "[]")) + Q
                    + "," + Q + "search" + Q + ":" + Q + esc(searchRaw) + Q
                    + "," + Q + "uin" + Q + ":" + Q + esc(prefs.getString("qq_uin", "3911006002")) + Q
                    + "}";
            dlog("State", "loadState searchRaw=[" + searchRaw + "] outLen=" + out.length());
            return out;
        }

        @JavascriptInterface
        public void saveState(String pickJson, String histJson, String searchJson, String uin) {
            /* commit 同步落盘：搜完立刻关面板也不会丢历史。
               searchJson 为空串时表示“前端还没加载历史，别覆盖”。 */
            android.content.SharedPreferences.Editor ed = prefs.edit()
                    .putString("pick", pickJson == null ? "" : pickJson)
                    .putString("hist", histJson == null ? "[]" : histJson)
                    .putString("qq_uin", uin == null ? "3911006002" : uin);
            boolean keepSearch = (searchJson == null || searchJson.isEmpty());
            if (!keepSearch) ed.putString("search_hist", searchJson);
            ed.commit();
            dlog("State", "saveState search=" + (keepSearch ? "保持原值" : searchJson.length() + "B"));
        }

        @JavascriptInterface
        public void setUin(String u) {
            cfgUin = u == null ? "" : u.trim();
            cfgDir = "";
            prefs.edit().putString("uin", cfgUin).putString("dir", "").apply();
            pttDir = null; uin = null;
            durCache.clear();
        }

        /** 打开文件选择器（走 FloatService 里的中转 Activity） */
        @JavascriptInterface
        public void pickAudio() {
            svc.runOnUi(() -> {
                try {
                    android.content.Intent i = new android.content.Intent(ctx, PickActivity.class);
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(i);
                } catch (Exception e) {
                    Toast.makeText(ctx, "打不开选择器：" + e, Toast.LENGTH_LONG).show();
                }
            });
        }

        /* ---- 窗口拖动 ---- */
        @JavascriptInterface
        public void dragStart() {
            svc.runOnUi(() -> dragHolding = true);
        }

        @JavascriptInterface
        public void dragBy(final float dxDp, final float dyDp) {
            svc.runOnUi(() -> {
                if (!dragHolding) return;
                moveBy(Math.round(dxDp * ctx.getResources().getDisplayMetrics().density),
                        Math.round(dyDp * ctx.getResources().getDisplayMetrics().density));
            });
        }

        @JavascriptInterface
        public void dragEnd() {
            svc.runOnUi(() -> {
                dragHolding = false;
                saveGeom();
            });
        }

        /* ---- 窗口缩放 ---- */
        @JavascriptInterface
        public void resizeStart() {
            svc.runOnUi(() -> {
                resizeHolding = true;
                if (lp != null) {
                    resizeBaseW = lp.width;
                    resizeBaseH = lp.height;
                }
            });
        }

        @JavascriptInterface
        public void resizeBy(final float dwDp, final float dhDp) {
            svc.runOnUi(() -> {
                if (!resizeHolding) return;
                float d = ctx.getResources().getDisplayMetrics().density;
                resizeTo(resizeBaseW + Math.round(dwDp * d),
                        resizeBaseH + Math.round(dhDp * d));
            });
        }

        @JavascriptInterface
        public void resizeEnd() {
            svc.runOnUi(() -> {
                resizeHolding = false;
                saveGeom();
            });
        }

        /* ---- 窗口控制 ---- */
        @JavascriptInterface
        public void closePanel() {
            svc.runOnUi(Panel.this::hide);
        }

        @JavascriptInterface
        public void killBall() {
            svc.runOnUi(() -> {
                hide();
                svc.stopSelfAndBall();
            });
        }

        @JavascriptInterface
        public void toast(String m) {
            svc.runOnUi(() -> Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public float density() {
            return ctx.getResources().getDisplayMetrics().density;
        }

        /* ---- 调试开关 ---- */
        @JavascriptInterface
        public boolean debugEnabled() {
            try { return dbg().isEnabled(); } catch (Exception e) { return false; }
        }

        @JavascriptInterface
        public int debugPort() {
            try { return dbg().getPort(); } catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public void debugSet(boolean on) {
            svc.runOnUi(() -> {
                try {
                    dbg().setEnabled(on);
                } catch (Exception e) {
                    Log.w(TAG, "debugSet " + e);
                }
            });
        }

        /* ---- 窗口焦点（搜索需要键盘） ---- */
        @JavascriptInterface
        public void inputFocus(boolean on) {
            svc.runOnUi(() -> setInputFocus(on));
        }

        /* ---- 在线搜索 ---- */
        @JavascriptInterface
        public void search(String keyword, int page) {
            doSearch(keyword, page);
        }

        @JavascriptInterface
        public void loadHotChart() {
            Panel.this.loadHotChart(0);
        }

        @JavascriptInterface
        public void loadChart(int which) {
            Panel.this.loadHotChart(which);
        }

        /** 试听热歌榜第 index 首（用独立缓存，不动搜索结果） */
        @JavascriptInterface
        public void playHot(int index) {
            Panel.this.previewHot(index);
        }

        /** 用热歌榜第 index 首替换 */
        @JavascriptInterface
        public void useHot(int index) {
            Panel.this.useHot(index);
        }

        @JavascriptInterface
        public void useSong(int index) {
            Panel.this.useSong(index);
        }

        @JavascriptInterface
        public void previewSong(int index) {
            Panel.this.previewSong(index);
        }

        @JavascriptInterface
        public void stopPreview() {
            Panel.this.stopPreview();
        }
        @JavascriptInterface
        public void qrLoginStart() { Panel.this.qrLoginStart(); }
        @JavascriptInterface
        public void qrLoginStop() { Panel.this.qrLoginStop(); }
        @JavascriptInterface
        public String loginAccount() { return Panel.this.loginAccount(); }
        @JavascriptInterface
        public void logoutMusic() { Panel.this.logoutMusic(); }
    }

    /* ================= 调试 ================= */
    private DebugHub dbg;

    private DebugHub dbg() {
        if (dbg == null) {
            dbg = DebugHub.get(ctx);
            dbg.startIfEnabled();
        }
        return dbg;
    }

    private void dlog(String tag, String msg) {
        try { dbg().log(tag, msg); } catch (Exception ignored) { }
    }

    /* ================= 在线搜索（网易云） ================= */
    private MusicApi musicApi;
    private final java.util.List<MusicApi.Song> lastSongs = new java.util.ArrayList<>();
    private volatile boolean searching;

    private MusicApi api() {
        if (musicApi == null) {
            musicApi = new MusicApi(m -> Log.w(TAG, "MusicApi: " + m));
            musicApi.setMusicU(prefs.getString("mu_cookie", ""));
        }
        return musicApi;
    }

    /* ---------- 网易云扫码登录 ---------- */
    private volatile boolean qrRunning = false;
    private android.webkit.WebView qrWeb = null;
    private android.widget.FrameLayout qrHost = null;

    private void qrEmit(int code) {
        if (web == null) return;
        final String js = "window.onQrState && window.onQrState(" + code + ")";
        web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
    }

    private void qrEmitKey(String content) {
        if (web == null) return;
        final String js = "window.onQrKey && window.onQrKey(" + qq(content) + ")";
        web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
    }

    private void qrEmitDone(String nick, String avatar) {
        if (web == null) return;
        StringBuilder sb = new StringBuilder();
        sb.append("window.onQrLoginDone && window.onQrLoginDone({nick:");
        sb.append(qq(nick)).append(",avatar:").append(qq(avatar));
        sb.append(",account:").append(loginAccount()).append("})");
        final String js = sb.toString();
        dlog("QrLogin", "登录成功回调 len=" + js.length());
        web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
    }

    /** 简易 JS 字符串字面量（含引号）。 */
    private static String qq(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 8);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') b.append("\\\"");
            else if (c == '\\') b.append("\\\\");
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        b.append('"');
        return b.toString();
    }

    void qrLoginStart() {
        if (qrRunning) return;
        qrRunning = true;
        /* 先看看 WebView 里是否已有可用 cookie：有就直接登录了，不用扫码 */
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
                String cookies = cm.getCookie("https://music.163.com");
                if (cookies != null && cookies.contains("MUSIC_U=")) {
                    dlog("QrLogin", "WebView 已有 cookie，直接校验");
                    checkMusicCookie();
                }
            } catch (Exception ignored) { }
        });
        new Thread(() -> {
            try {
                Thread.sleep(1200);   /* 给上面那次校验一点时间 */
                if (!qrRunning) return;
                String key = api().qrKey();
                if (key == null) { qrEmit(-1); return; }
                final String content = MusicApi.qrContent(key);
                qrEmitKey(content);
                openQrWeb(content);
                long deadline = System.currentTimeMillis() + 5 * 60 * 1000L;
                int last = -999;
                while (qrRunning && System.currentTimeMillis() < deadline) {
                    java.util.concurrent.atomic.AtomicReference<String> cookie =
                            new java.util.concurrent.atomic.AtomicReference<>(null);
                    int code = api().qrCheck(key, cookie);
                    if (code != last) { dlog("QrLogin", "状态=" + code); last = code; }
                    if (code == 803) {
                        String mu = cookie.get();
                        if (mu != null && !mu.isEmpty()) {
                            api().setMusicU(mu);
                            prefs.edit().putString("mu_cookie", mu).apply();
                            String nick = "", avatar = "";
                            String acc = api().accountInfo();
                            if (acc != null) {
                                String n = MusicApi.Json.str(acc, "nick");
                                String a = MusicApi.Json.str(acc, "avatar");
                                nick = (n == null ? "" : n);
                                avatar = (a == null ? "" : a);
                                prefs.edit().putString("mu_nick", nick)
                                        .putString("mu_avatar", avatar).apply();
                            }
                            qrEmitDone(nick, avatar);
                            qrEmit(803);
                            return;
                        }
                    }
                    if (code == 800) {
                        qrEmit(800);
                        String nk = api().qrKey();
                        if (nk == null) return;
                        key = nk;
                        qrEmitKey(MusicApi.qrContent(nk));
                    } else if (code == 801 || code == 802) {
                        qrEmit(code);
                        checkMusicCookie();
                    } else if (code < 0) {
                        qrEmit(-1);
                        return;
                    }
                    Thread.sleep(2500);
                }
                qrEmit(-1);
            } catch (Exception e) {
                dlog("QrLogin", "异常 " + e);
                qrEmit(-1);
            } finally {
                qrRunning = false;
            }
        }, "qr-login").start();
    }

    /** 独立窗口打开网易云登录页：不叠在面板上，避免拖动闪烁；层级高于悬浮球。 */
    private void openQrWeb(final String url) {
        if (ctx == null) return;
        /* WebView 必须在有 Looper 的线程创建 —— 统一丢回主线程 */
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> openQrWebMain(url));
    }

    private void openQrWebMain(final String url) {
        try {
            if (qrWeb != null) return;
            android.widget.FrameLayout host = new android.widget.FrameLayout(ctx);
            host.setBackgroundColor(0xFFFFFFFF);

            android.webkit.WebView wv = new android.webkit.WebView(ctx);
            android.webkit.WebSettings ws = wv.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setDomStorageEnabled(true);
            ws.setUserAgentString("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");
            ws.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            ws.setUseWideViewPort(true);
            ws.setLoadWithOverviewMode(true);
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(wv, true);
            wv.setBackgroundColor(0xFFFFFFFF);

            wv.setWebViewClient(new android.webkit.WebViewClient() {
                @Override
                public void onPageFinished(android.webkit.WebView v, String u) {
                    dlog("QrLogin", "页面完成 " + u);
                    checkMusicCookie();
                }
            });

            android.widget.FrameLayout.LayoutParams wlp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            host.addView(wv, wlp);

            /* 顶部关闭条，避免“没按钮出不去” */
            android.widget.LinearLayout bar = new android.widget.LinearLayout(ctx);
            bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            bar.setBackgroundColor(0xFFF7F8FA);
            bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
            bar.setPadding(dp2(12), dp2(8), dp2(12), dp2(8));

            android.widget.TextView ttl = new android.widget.TextView(ctx);
            ttl.setText("网易云登录");
            ttl.setTextSize(14);
            ttl.setTextColor(0xFF4B5158);
            android.widget.LinearLayout.LayoutParams tlp = new android.widget.LinearLayout.LayoutParams(
                    0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            bar.addView(ttl, tlp);

            android.widget.TextView close = new android.widget.TextView(ctx);
            close.setText("关闭");
            close.setTextSize(14);
            close.setTextColor(0xFF7C5CFF);
            close.setPadding(dp2(12), dp2(4), dp2(4), dp2(4));
            close.setOnClickListener(v -> closeQrWeb());
            bar.addView(close);

            android.widget.FrameLayout.LayoutParams blp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.gravity = android.view.Gravity.TOP;
            host.addView(bar, blp);

            /* WebView 顶部留出关闭条高度 */
            wlp.topMargin = dp2(40);

            wv.loadUrl(url);

            android.view.WindowManager wm =
                    (android.view.WindowManager) ctx.getSystemService(android.content.Context.WINDOW_SERVICE);
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int ww = (int) (dm.widthPixels * 0.92f);
            int hh = (int) (dm.heightPixels * 0.85f);
            android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                    ww, hh,
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
                            ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : android.view.WindowManager.LayoutParams.TYPE_PHONE,
                    android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    android.graphics.PixelFormat.OPAQUE);
            lp.gravity = android.view.Gravity.CENTER;
            /* 圆角卡片：给 host 加一层描边背景 */
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setColor(0xFFFFFFFF);
            bg.setCornerRadius(dp2(16));
            bg.setStroke(dp2(1), 0xFFE6E9ED);
            host.setBackground(bg);
            host.setClipToOutline(true);
            host.setElevation(dp2(12));

            wm.addView(host, lp);
            qrWeb = wv;
            qrHost = host;
            dlog("QrLogin", "独立登录窗口已打开");
        } catch (Exception e) {
            dlog("QrLogin", "openQrWeb 失败 " + e);
        }
    }

    private int dp2(int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private void closeQrWeb() {
        final android.widget.FrameLayout host = qrHost;
        final android.webkit.WebView wv = qrWeb;
        qrHost = null;
        qrWeb = null;
        if (host == null && wv == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> closeQrWebMain(host, wv));
    }

    private void closeQrWebMain(android.widget.FrameLayout host, android.webkit.WebView wv) {
        try {
            android.view.WindowManager wm =
                    (android.view.WindowManager) ctx.getSystemService(android.content.Context.WINDOW_SERVICE);
            if (host != null) {
                try { wm.removeViewImmediate(host); } catch (Exception ignored) { }
            }
            if (wv != null) {
                try { wv.stopLoading(); wv.loadUrl("about:blank"); wv.destroy(); } catch (Exception ignored) { }
            }
            dlog("QrLogin", "登录窗口已关闭");
        } catch (Exception e) {
            dlog("QrLogin", "closeQrWeb " + e);
        }
    }

    private volatile boolean cookieChecking = false;

    /** 从 WebView 的 cookie 里捞 MUSIC_U，捞到就完成登录。 */
    private void checkMusicCookie() {
        if (cookieChecking) return;
        cookieChecking = true;
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            String cookies = cm.getCookie("https://music.163.com");
            if (cookies == null) return;
            String mu = null;
            for (String part : cookies.split(";")) {
                String t = part.trim();
                if (t.startsWith("MUSIC_U=")) {
                    String v = t.substring("MUSIC_U=".length()).trim();
                    if (!v.isEmpty() && !v.equals("undefined")) mu = v;
                }
            }
            if (mu == null) return;

            /* 关键：不能一读到 cookie 就认成功，必须真的能查到账号才算登录 */
            final String incoming = mu;
            new Thread(() -> {
                MusicApi probe = new MusicApi(m -> dlog("QrLogin", "probe " + m));
                probe.setMusicU(incoming);
                String acc = probe.accountInfo();
                if (acc == null) {
                    dlog("QrLogin", "cookie 存在但账号无效，继续等待登录");
                    return;
                }
                String n = MusicApi.Json.str(acc, "nick");
                String a = MusicApi.Json.str(acc, "avatar");
                String nick = (n == null ? "" : n);
                String avatar = (a == null ? "" : a);
                if (nick.isEmpty()) {
                    dlog("QrLogin", "cookie 有效但昵称为空，继续等待");
                    return;
                }
                api().setMusicU(incoming);
                /* 用 commit 同步落盘：后面马上要读回来渲染账户条 */
                prefs.edit()
                        .putString("mu_cookie", incoming)
                        .putString("mu_nick", nick)
                        .putString("mu_avatar", avatar)
                        .commit();
                dlog("QrLogin", "登录确认 昵称=" + nick + " avatarLen=" + avatar.length());
                qrRunning = false;
                qrEmitDone(nick, avatar);
                qrEmit(803);
                closeQrWeb();
            }, "qr-account").start();
        } catch (Exception e) {
            dlog("QrLogin", "checkMusicCookie " + e);
        } finally {
            /* 短暂锁，避免同一秒内反复探测接口 */
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> cookieChecking = false, 1500);
        }
    }

    void qrLoginStop() {
        qrRunning = false;
        closeQrWeb();
    }

    String loginAccount() {
        try {
            String nick = prefs.getString("mu_nick", "");
            String avatar = prefs.getString("mu_avatar", "");
            String cookie = prefs.getString("mu_cookie", "");
            boolean on = (cookie != null && !cookie.isEmpty());
            /* 键名必须带双引号才是合法 JSON，否则前端 JSON.parse 直接抛错 */
            StringBuilder sb = new StringBuilder();
            sb.append("{\"loggedIn\":").append(on);
            sb.append(",\"nick\":").append(qq(nick));
            sb.append(",\"avatar\":").append(qq(avatar)).append('}');
            String out = sb.toString();
            dlog("Account", "loginAccount called -> cookieLen=" + (cookie == null ? 0 : cookie.length())
                    + " nick=[" + nick + "] avatarLen=" + (avatar == null ? 0 : avatar.length())
                    + " out=" + out);
            return out;
        } catch (Exception e) {
            dlog("Account", "loginAccount 异常 " + e);
            return "{\"loggedIn\":false,\"nick\":\"\",\"avatar\":\"\"}";
        }
    }

    void logoutMusic() {
        prefs.edit().remove("mu_cookie").remove("mu_nick").remove("mu_avatar").apply();
        if (musicApi != null) musicApi.setMusicU("");
    }

    /** 搜索结果转 JS 回调：window.onSearchResult(ok, json) */
    private final java.util.List<MusicApi.Song> hotSongs = new java.util.ArrayList<>();

    /** 拉某个榜单：0热歌 1飙升 2新歌 3原创。写入独立缓存，不碰搜索结果。 */
    void loadHotChart(final int which) {
        new Thread(() -> {
            try {
                java.util.List<MusicApi.Song> list = api().chart(which);
                synchronized (hotSongs) {
                    hotSongs.clear();
                    hotSongs.addAll(list);
                }
                String json = songsToJson(list);
                dlog("Hot", "榜单(" + which + ") " + list.size() + " 首，json=" + json.length() + "B");
                postHot(true, json);
            } catch (Exception e) {
                dlog("Hot", "失败 " + e);
                postHot(false, "\"" + esc(String.valueOf(e)) + "\"");
            }
        }, "hot-chart").start();
    }

    /** 把榜单第 index 首临时登记到 lastSongs，返回对应索引 */
    private int registerHot(int index) {
        MusicApi.Song s;
        synchronized (hotSongs) {
            if (index < 0 || index >= hotSongs.size()) return -1;
            s = hotSongs.get(index);
        }
        synchronized (lastSongs) {
            /* 已在列表里就直接用，避免重复堆积 */
            for (int i = 0; i < lastSongs.size(); i++) {
                if (lastSongs.get(i).id == s.id) return i;
            }
            lastSongs.add(s);
            return lastSongs.size() - 1;
        }
    }

    void previewHot(int index) {
        int i = registerHot(index);
        if (i >= 0) previewSong(i);
    }

    void useHot(int index) {
        int i = registerHot(index);
        if (i >= 0) useSong(i);
    }

    private void postHot(boolean ok, String json) {
        if (web == null) return;
        final String js = "window.onHotChart && window.onHotChart(" + ok + "," + json + ")";
        web.post(() -> {
            try {
                web.evaluateJavascript(js, null);
            } catch (Exception ignored) { }
        });
    }

    private void postSearch(boolean ok, String json) {
        if (web == null) { dlog("Search", "web 为 null，回调丢弃"); return; }
        final String js = "window.onSearchResult && window.onSearchResult(" + ok + "," + json + ")";
        dlog("Search", "回调长度=" + js.length() + " 前 120 字=" + js.substring(0, Math.min(120, js.length())));
        web.post(() -> {
            try {
                web.evaluateJavascript(js, v -> dlog("Search", "回调结果=" + v));
            } catch (Exception e) {
                dlog("Search", "evaluate 异常=" + e);
            }
        });
    }

    /** 下载完成后回给 JS：window.onSongReady(ok, msg) */
    private void postSongReady(boolean ok, String msg) {
        if (web == null) return;
        final String js = "window.onSongReady && window.onSongReady(" + ok + "," + jsStr(msg) + ")";
        web.post(() -> { try { web.evaluateJavascript(js, null); } catch (Exception ignored) { } });
    }

    /** 搜索：后台线程跑，结果回 JS */
    void doSearch(final String keyword, final int page) {
        if (searching) { postSearch(false, "正在搜索中"); return; }
        searching = true;
        new Thread(() -> {
            String json;
            boolean ok = true;
            java.util.List<MusicApi.Song> list = new java.util.ArrayList<>();
            String err = "";
            long t0 = System.currentTimeMillis();
            try {
                int limit = 20;
                int offset = Math.max(0, page) * limit;
                dlog("Search", "关键词=" + keyword + " page=" + page + " offset=" + offset);
                list = api().search(keyword, offset, limit);
                long ms = System.currentTimeMillis() - t0;
                dlog("Search", "返回 " + list.size() + " 条，耗时 " + ms + "ms");
                if (list.isEmpty()) { err = "没搜到，换个词试试"; ok = false; }
            } catch (Exception e) {
                ok = false;
                err = "网络不通：" + e.getMessage();
                Log.w(TAG, "search " + e);
                dlog("Search", "失败 " + e);
            }
            synchronized (lastSongs) {
                if (ok) { lastSongs.clear(); lastSongs.addAll(list); }
            }
            if (ok) {
                // 批量补真实封面 URL
                try {
                    java.util.Map<Long,String> pics = api().picUrls(list);
                    if (!pics.isEmpty()) {
                        synchronized (lastSongs) {
                            for (MusicApi.Song s : lastSongs) {
                                String u = pics.get(s.id);
                                if (u != null) s.picUrl = u;
                            }
                        }
                    }
                } catch (Exception ignored) { }
                json = songsToJson(list);
            }
            else json = err;
            searching = false;
            final boolean fok = ok; final int fpage = Math.max(0, page); final int fcnt = ok ? list.size() : 0;
            web.post(() -> {
                String js = "window.onSearchPage && window.onSearchPage(" + fok + "," + fpage + "," + fcnt + ")";
                try { if (web != null) web.evaluateJavascript(js, null); } catch (Exception ignored) { }
            });
            postSearch(ok, json);
        }, "song-search").start();
    }

    /**
     * 给 JSON 字符串字段做转义。
     * 注意：jsStr 是给 JS 字符串字面量用的，不能拿来拼 JSON ——
     * 歌名里出现 \u2028、控制字符时会直接把 JSON 打断。
     */
    private static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 8);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    private static String songsToJson(java.util.List<MusicApi.Song> list) {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            MusicApi.Song s = list.get(i);
            if (i > 0) b.append(',');
            b.append('{');
            b.append("\"id\":").append(s.id).append(',');
            b.append("\"name\":").append(jsonStr(s.name)).append(',');
            b.append("\"artists\":").append(jsonStr(s.artists)).append(',');
            b.append("\"album\":").append(jsonStr(s.album)).append(',');
            b.append("\"dur\":").append(jsonStr(s.durationText())).append(',');
            b.append("\"pic\":").append(jsonStr(s.picUrl)).append(',');
            b.append("\"fee\":").append(s.fee);
            b.append('}');
        }
        b.append(']');
        return b.toString();
    }

    /** 点选搜索结果：取地址 + 下载 + 交给面板 */
    void useSong(final int index) {
        MusicApi.Song s;
        synchronized (lastSongs) {
            if (index < 0 || index >= lastSongs.size()) { postSongReady(false, "结果已失效"); return; }
            s = lastSongs.get(index);
        }
        new Thread(() -> {
            long t0 = System.currentTimeMillis();
            try {
                dlog("Song", "取地址 id=" + s.id + " " + s.name);
                MusicApi.PlayUrl pu = api().resolvePlayUrl(s.id);
                if (pu == null || pu.url == null) {
                    dlog("Song", "无可用地址 id=" + s.id);
                    postSongReady(false, "这首没有可用地址（VIP/版权）");
                    return;
                }
                /* 试听片段：只有 30 秒左右，不能当完整歌替换 */
                if (pu.trial) {
                    dlog("Song", "试听片段，拒绝 id=" + s.id);
                    postSongReady(false, "这是 VIP 歌曲，只能听试听片段，无法下载完整版");
                    return;
                }
                /* 二次校验：把接口给的时长和预期对一下，多一层保险 */
                if (pu.durationMs > 0 && s.durationMs > 0 && pu.durationMs < s.durationMs * 0.8) {
                    dlog("Song", "时长不符（" + pu.durationMs + " vs " + s.durationMs + "），判为试听");
                    postSongReady(false, "这是 VIP 歌曲，只能听试听片段，无法下载完整版");
                    return;
                }
                long t1 = System.currentTimeMillis();
                byte[] bytes = api().download(pu.url);
                long t2 = System.currentTimeMillis();
                dlog("Song", "下载 " + bytes.length + " 字节，解析+"
                        + (t1 - t0) + "ms 下载+" + (t2 - t1) + "ms");
                String safe = safeSongName(s.artists, s.name);
                // 回到 UI 线程交给面板（和选文件走同一条链路）
                svc.runOnUi(() -> setPicked(bytes, safe));
                postSongReady(true, s.name);
            } catch (Exception e) {
                Log.w(TAG, "useSong " + e);
                dlog("Song", "失败 " + e);
                postSongReady(false, e.getMessage() == null ? "下载失败" : e.getMessage());
            }
        }, "song-dl").start();
    }

    /* ================= 试听 ================= */
    private volatile String previewId = null;   // 当前试听歌曲标识
    private volatile java.io.File previewFile = null;

    void previewSong(final int index) {
        MusicApi.Song s;
        synchronized (lastSongs) {
            if (index < 0 || index >= lastSongs.size()) return;
            s = lastSongs.get(index);
        }
        // 已缓存：直接给前端地址
        java.io.File dir = new java.io.File(ctx.getFilesDir(), "preview");
        if (!dir.exists()) dir.mkdirs();
        String fname = "p" + s.id + ".mp3";
        java.io.File f = new java.io.File(dir, fname);
        if (f.exists() && f.length() > 1024) {
            servePreview(s, f);
            return;
        }
        postPreviewState("loading", index);
        new Thread(() -> {
            try {
                dlog("Preview", "取地址 id=" + s.id + " " + s.name);
                String url = api().resolveUrl(s.id);
                if (url == null) { postPreviewState("error", index); return; }
                byte[] bytes = api().download(url);
                java.io.FileOutputStream fo = new java.io.FileOutputStream(f);
                fo.write(bytes); fo.close();
                // 清理：最多保留 3 个预览文件
                java.io.File[] all = dir.listFiles();
                if (all != null && all.length > 3) {
                    java.util.Arrays.sort(all, (a,b) -> Long.compare(a.lastModified(), b.lastModified()));
                    for (int i = 0; i < all.length - 3; i++) all[i].delete();
                }
                dlog("Preview", "缓存完成 " + bytes.length + "B id=" + s.id);
                servePreview(s, f);
            } catch (Exception e) {
                Log.w(TAG, "preview " + e);
                dlog("Preview", "失败 " + e);
                postPreviewState("error", index);
            }
        }, "song-preview").start();
    }

    private void servePreview(MusicApi.Song s, java.io.File f) {
        if (server == null) { postPreviewState("error", -1); return; }
        // 记录待预览文件，LocalServer 通过 /preview?name= 读取
        server.setPreviewFile(f);
        previewId = String.valueOf(s.id);
        previewFile = f;
        final String url = "http://127.0.0.1:" + serverPort() + "/preview?name=" + java.net.URLEncoder.encode(f.getName());
        final int idx = indexOfSong(s);
        web.post(() -> {
            String js = "window.onPreviewReady && window.onPreviewReady(" + idx + "," + jsStr(url) + ")";
            try { if (web != null) web.evaluateJavascript(js, null); } catch (Exception ignored) { }
        });
    }

    private int indexOfSong(MusicApi.Song s) {
        synchronized (lastSongs) {
            for (int i = 0; i < lastSongs.size(); i++) if (lastSongs.get(i).id == s.id) return i;
        }
        return -1;
    }

    private int serverPort() {
        try {
            return server.port();
        } catch (Exception e) { return 0; }
    }

    void stopPreview() {
        web.post(() -> {
            try { if (web != null) web.evaluateJavascript("window._pvPause && window._pvPause()", null); } catch (Exception ignored) { }
        });
    }

    private void postPreviewState(String st, int idx) {
        web.post(() -> {
            String js = "window.onPreviewState && window.onPreviewState(" + jsStr(st) + "," + idx + ")";
            try { if (web != null) web.evaluateJavascript(js, null); } catch (Exception ignored) { }
        });
    }

    private static String safeSongName(String artists, String name) {
        String a = artists == null ? "" : artists.trim();
        String n = name == null ? "audio" : name.trim();
        int i = a.indexOf(" / ");
        if (i > 0) a = a.substring(0, i);
        String base = a.isEmpty() ? n : (a + " - " + n);
        StringBuilder b = new StringBuilder();
        for (char c : base.toCharArray()) {
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?'
                    || c == '"' || c == '<' || c == '>' || c == '|') continue;
            b.append(c);
        }
        String out = b.toString().trim();
        if (out.isEmpty()) out = "audio";
        if (out.length() > 60) out = out.substring(0, 60);
        return out + ".mp3";
    }
    /* ---- 在线搜索结束 ---- */

    /* 拖动/缩放的持有状态（供 Bridge 用） */
    private boolean dragHolding, resizeHolding;
    private int resizeBaseW, resizeBaseH;

    static String esc(String s) {
        if (s == null) return "";
        return s.replace(BS2, BS2 + BS2).replace(Q, QS);
    }
}