package com.slk.voicehelper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 网易云音乐网页端接口封装（匿名可用，无需登录）。
 * 只做：搜索、取播放地址、下载。
 */
final class MusicApi {

    interface Log { void onLog(String s); }

    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
    private static final String REFERER = "https://music.163.com/";
    private static final int TIMEOUT_MS = 12000;
    private static final int MAX_AUDIO_BYTES = 16 * 1024 * 1024;

    private final Log log;

    /* MUSIC_U 登录票据；为空表示匿名。 */
    private volatile String musicU = "";

    MusicApi(Log log) { this.log = log; }

    void setMusicU(String v) { this.musicU = (v == null ? "" : v.trim()); }
    String getMusicU() { return musicU; }
    boolean isLoggedIn() { return !musicU.isEmpty(); }

    private String cookieHeader() {
        /* os=pc 让网页端播放地址接口返回更高码率 */
        return musicU.isEmpty()
                ? "os=pc; appver=2.9.7"
                : "os=pc; appver=2.9.7; MUSIC_U=" + musicU;
    }

    /* ================== 搜索结果 ================== */
    static final class Song {
        long id;
        String name = "";
        String artists = "";
        String album = "";
        long durationMs;
        String picUrl = "";
        int fee;

        String durationText() {
            long sec = Math.max(0, durationMs / 1000);
            return (sec / 60) + ":" + (sec % 60 < 10 ? "0" : "") + (sec % 60);
        }
    }

    List<Song> search(String keyword, int offset, int limit) throws IOException {
        List<Song> out = new ArrayList<>();
        if (keyword == null || keyword.trim().isEmpty()) return out;

        String url = "https://music.163.com/api/search/get/web?s="
                + URLEncoder.encode(keyword, "UTF-8")
                + "&type=1&limit=" + limit + "&offset=" + offset;

        String body = httpGet(url, TIMEOUT_MS);
        if (body == null) return out;

        String resultObj = Json.obj(body, "result");
        if (resultObj == null) return out;
        String songs = Json.arr(resultObj, "songs");
        if (songs == null) return out;

        List<String> items = Json.splitArray(songs);
        for (String it : items) {
            Song s = new Song();
            s.id = Json.longVal(it, "id");
            s.name = Json.str(it, "name");
            String albumObj = Json.obj(it, "album");
            s.album = albumObj == null ? "" : Json.str(albumObj, "name");
            s.durationMs = Json.longVal(it, "duration");
            s.fee = (int) Json.longVal(it, "fee");

            String arr = Json.arr(it, "artists");
            StringBuilder ab = new StringBuilder();
            if (arr != null) {
                for (String a : Json.splitArray(arr)) {
                    String n = Json.str(a, "name");
                    if (n == null || n.isEmpty()) continue;
                    if (ab.length() > 0) ab.append(" / ");
                    ab.append(n);
                }
            }
            s.artists = ab.toString();

            if (albumObj != null) {
                // picId 是数字（不是字符串），用 longVal 取
                long picId = Json.longVal(albumObj, "picId");
                if (picId > 0) {
                    s.picUrl = "https://p4.music.126.net/" + picId + ".jpg?param=200y200";
                }
            }

            if (s.id > 0 && s.name != null && !s.name.isEmpty()) out.add(s);
        }
        return out;
    }

    /* 批量取封面真实 URL：song/detail 接口，ids 用逗号分隔 */
    java.util.Map<Long,String> picUrls(java.util.List<Song> songs) {
        java.util.Map<Long,String> map = new java.util.HashMap<>();
        if (songs == null || songs.isEmpty()) return map;
        StringBuilder ids = new StringBuilder();
        for (Song s : songs) {
            if (ids.length() > 0) ids.append(',');
            ids.append(s.id);
        }
        try {
            String url = "https://music.163.com/api/song/detail?ids=%5B" + ids + "%5D";
            String body = httpGet(url, TIMEOUT_MS);
            if (body == null) return map;
            String arr = Json.arr(body, "songs");
            if (arr == null) return map;
            for (String it : Json.splitArray(arr)) {
                long id = Json.longVal(it, "id");
                String albumObj = Json.obj(it, "album");
                if (albumObj == null) continue;
                String pic = Json.str(albumObj, "picUrl");
                if (id > 0 && pic != null && !pic.isEmpty()) {
                    map.put(id, pic + "?param=120y120");
                }
            }
        } catch (Exception e) {
            if (log != null) log.onLog("picUrls: " + e);
        }
        return map;
    }

    /* ================== 热歌榜 ================== */

    /** 榜单 ID：0热歌 1飙升 2新歌 3原创 */
    private static final long[] CHART_IDS = {3778678L, 19723756L, 3779629L, 2884035L};
    private static final int HOT_CACHE_MS = 10 * 60 * 1000;

    private final java.util.Map<Long, List<Song>> chartCache = new java.util.HashMap<>();
    private final java.util.Map<Long, Long> chartCacheAt = new java.util.HashMap<>();

    /** 拉取热歌榜（兼容旧调用）。 */
    List<Song> hotChart() { return chart(0); }

    /** 按索引拉榜单：0热歌 1飙升 2新歌 3原创。 */
    synchronized List<Song> chart(int which) {
        final long id = CHART_IDS[Math.max(0, Math.min(CHART_IDS.length - 1, which))];
        long now = System.currentTimeMillis();
        List<Song> cached = chartCache.get(id);
        Long at = chartCacheAt.get(id);
        if (cached != null && at != null && (now - at) < HOT_CACHE_MS) {
            log.onLog("chart(" + which + ") 命中缓存 " + cached.size() + " 首");
            return cached;
        }
        List<Song> out = new ArrayList<>();
        List<Song> fallback = cached == null ? out : cached;
        try {
            String url = "https://music.163.com/api/playlist/detail?id=" + id;
            String body = httpGet(url, TIMEOUT_MS);
            if (body == null) return fallback;
            String resultObj = Json.obj(body, "result");
            if (resultObj == null) return fallback;
            String tracks = Json.arr(resultObj, "tracks");
            if (tracks == null) return fallback;
            for (String it : Json.splitArray(tracks)) {
                Song s = new Song();
                s.id = Json.longVal(it, "id");
                s.name = Json.str(it, "name");
                String albumObj = Json.obj(it, "album");
                if (albumObj != null) {
                    s.album = Json.str(albumObj, "name");
                    String pic = Json.str(albumObj, "picUrl");
                    if (pic == null) pic = "";
                    /* 网易云返回 http://，本地页面是 http://127.0.0.1，
                       混合内容策略会拦 http 图片 → 统一换成 https */
                    if (pic.startsWith("http://")) pic = "https://" + pic.substring(7);
                    s.picUrl = pic.isEmpty() ? "" : pic + "?param=120y120";
                }
                s.durationMs = Json.longVal(it, "duration");
                s.fee = (int) Json.longVal(it, "fee");
                StringBuilder ab = new StringBuilder();
                String arr = Json.arr(it, "artists");
                if (arr != null) {
                    for (String a : Json.splitArray(arr)) {
                        String n = Json.str(a, "name");
                        if (n == null || n.isEmpty()) continue;
                        if (ab.length() > 0) ab.append(" / ");
                        ab.append(n);
                    }
                }
                s.artists = ab.toString();
                out.add(s);
            }
            if (!out.isEmpty()) {
                chartCache.put(id, out);
                chartCacheAt.put(id, now);
            }
            log.onLog("chart(" + which + ") 拉取 " + out.size() + " 首");
            return out;
        } catch (Exception e) {
            log.onLog("chart: " + e);
            return fallback;
        }
    }

    /* ================== 取播放地址 ================== */
    /** 播放地址解析结果。isTrial=true 表示只能拿到试听片段。 */
    static final class PlayUrl {
        String url;
        boolean trial;      // freeTrialInfo 非空 = 试听片段
        long size;          // 字节数
        long br;            // 码率
        long durationMs;
    }

    String resolveUrl(long id) {
        PlayUrl p = resolvePlayUrl(id);
        return p == null ? null : p.url;
    }

    /** 完整解析：同时判断是不是试听片段。 */
    PlayUrl resolvePlayUrl(long id) {
        String url = "https://music.163.com/api/song/enhance/player/url?id=" + id
                + "&ids=%5B" + id + "%5D&br=320000";
        try {
            String body = httpGet(url, TIMEOUT_MS);
            if (body == null) return null;
            String data = Json.arr(body, "data");
            if (data == null) return null;
            List<String> items = Json.splitArray(data);
            if (items.isEmpty()) return null;
            String first = items.get(0);
            long code = Json.longVal(first, "code");
            String u = Json.str(first, "url");
            if (code != 200 || u == null || u.isEmpty()) return null;

            PlayUrl out = new PlayUrl();
            out.url = u;
            out.size = Json.longVal(first, "size");
            out.br = Json.longVal(first, "br");
            out.durationMs = Json.longVal(first, "time");
            /* freeTrialInfo 非 null 且不是 "null" 字符串 → 试听片段 */
            String ft = Json.obj(first, "freeTrialInfo");
            out.trial = (ft != null && !ft.trim().isEmpty() && !"null".equals(ft.trim()));
            log.onLog("resolvePlayUrl id=" + id + " trial=" + out.trial
                    + " size=" + out.size + " br=" + out.br + " type=" + Json.str(first, "type"));
            return out;
        } catch (Exception e) {
            log.onLog("resolvePlayUrl: " + e);
            return null;
        }
    }

    /* ================== 扫码登录 ================== */

    /** 创建二维码 key。返回 unikey，失败返回 null。 */
    String qrKey() {
        try {
            String body = httpGet("https://music.163.com/api/login/qrcode/unikey?type=1", TIMEOUT_MS);
            if (body == null) return null;
            String k = Json.str(body, "unikey");
            if (k == null || k.isEmpty()) return null;
            return k;
        } catch (Exception e) {
            log.onLog("qrKey: " + e);
            return null;
        }
    }

    /** 二维码里要画的内容。 */
    static String qrContent(String unikey) {
        return "https://music.163.com/login?codekey=" + unikey;
    }

    /**
     * 轮询扫码状态。
     * 返回 801 等待扫码 / 802 已扫待确认 / 800 过期 / 803 成功（此时把 MUSIC_U 写进 setter）
     * 其他情况返回 -1。
     */
    int qrCheck(String unikey, final java.util.concurrent.atomic.AtomicReference<String> cookieOut) {
        try {
            String body = http("POST",
                    "https://music.163.com/api/login/qrcode/client/login",
                    "key=" + URLEncoder.encode(unikey, "UTF-8") + "&type=1",
                    TIMEOUT_MS, cookieOut);
            if (body == null) return -1;
            long c = Json.longVal(body, "code");
            return (int) c;
        } catch (Exception e) {
            log.onLog("qrCheck: " + e);
            return -1;
        }
    }

    /** 用当前 cookie 查账号信息；未登录返回 null。 */
    String accountInfo() {
        if (musicU.isEmpty()) return null;
        try {
            String body = http("POST", "https://music.163.com/api/nuser/account/get", "", TIMEOUT_MS, null);
            if (body == null) return null;
            String profile = Json.obj(body, "profile");
            if (profile == null) return null;
            String nick = Json.str(profile, "nickname");
            if (nick == null || nick.isEmpty()) return null;
            String avatar = Json.str(profile, "avatarUrl");
            long uid = Json.longVal(profile, "userId");
            /* 会员类型：0 非会员 / 10 音乐包 / 11 黑胶VIP / 100 黑胶VIP（年）
               vipRights.redVipLevel 更准，优先用 */
            long vipType = Json.longVal(profile, "vipType");
            String vipRights = Json.obj(profile, "vipRights");
            long redVip = 0, musicPkg = 0;
            if (vipRights != null) {
                redVip = Json.longVal(vipRights, "redVipLevel");
                musicPkg = Json.longVal(vipRights, "musicPackageLevel");
            }
            StringBuilder sb = new StringBuilder(128);
            sb.append('{');
            sb.append('"').append("nick").append('"').append(':').append('"').append(esc(nick)).append('"');
            sb.append(',');
            sb.append('"').append("avatar").append('"').append(':').append('"')
                    .append(esc(avatar == null ? "" : avatar)).append('"');
            sb.append(',');
            sb.append('"').append("uid").append('"').append(':').append(uid);
            sb.append(',');
            sb.append('"').append("vipType").append('"').append(':').append(vipType);
            sb.append(',');
            sb.append('"').append("redVipLevel").append('"').append(':').append(redVip);
            sb.append(',');
            sb.append('"').append("musicPackageLevel").append('"').append(':').append(musicPkg);
            sb.append('}');
            return sb.toString();
        } catch (Exception e) {
            log.onLog("accountInfo: " + e);
            return null;
        }
    }

    /** 调试用：返回账号接口原始 JSON（截断）。 */
    String accountRaw() {
        try {
            String body = http("POST", "https://music.163.com/api/nuser/account/get", "", TIMEOUT_MS, null);
            if (body == null) return "{\"error\":\"null body\"}";
            return body.length() > 3000 ? body.substring(0, 3000) : body;
        } catch (Exception e) {
            return "{\"error\":\"" + esc(String.valueOf(e)) + "\"}";
        }
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(" ");
                    else b.append(c);
            }
        }
        return b.toString();
    }

    /* ================== 下载 ================== */
    byte[] download(String url) throws IOException {
        if (url == null || url.isEmpty()) throw new IOException("地址为空");
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", REFERER);
            c.setRequestProperty("Accept", "*/*");

            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);

            int len = c.getContentLength();
            if (len > MAX_AUDIO_BYTES) throw new IOException("文件过大 " + (len / 1024 / 1024) + "MB");

            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n, total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_AUDIO_BYTES) throw new IOException("文件过大");
                    bos.write(buf, 0, n);
                }
                if (total == 0) throw new IOException("音频为空");
                return bos.toByteArray();
            } finally {
                try { in.close(); } catch (IOException ignored) { }
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /* ================== HTTP ================== */
    private String httpGet(String url, int timeout) throws IOException {
        return http("GET", url, null, timeout, null);
    }

    /** 统一请求。cookieSink 不为 null 时，把响应 Set-Cookie 里的 MUSIC_U 写进去。 */
    private String http(String method, String url, String formBody, int timeout,
                        java.util.concurrent.atomic.AtomicReference<String> cookieSink)
            throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", REFERER);
            c.setRequestProperty("Accept", "*/*");
            c.setRequestProperty("Cookie", cookieHeader());
            if (formBody != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                byte[] data = formBody.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(data.length);
                java.io.OutputStream os = c.getOutputStream();
                try { os.write(data); } finally { try { os.close(); } catch (IOException ignored) { } }
            }
            int code = c.getResponseCode();
            if (cookieSink != null) {
                java.util.List<String> all = c.getHeaderFields()
                        .getOrDefault("Set-Cookie", java.util.Collections.<String>emptyList());
                for (String raw : all) {
                    if (raw == null) continue;
                    int i = raw.indexOf("MUSIC_U=");
                    if (i < 0) continue;
                    int s = i + "MUSIC_U=".length();
                    int e = raw.indexOf(';', s);
                    String v = (e < 0 ? raw.substring(s) : raw.substring(s, e)).trim();
                    if (!v.isEmpty()) cookieSink.set(v);
                }
            }
            if (code != 200) {
                log.onLog("http " + method + " " + code + " " + url);
                return null;
            }
            InputStream in = c.getInputStream();
            try {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } finally {
                try { in.close(); } catch (IOException ignored) { }
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /* ================== 迷你 JSON ================== */
    static final class Json {

        /**
         * 找 key 对应的值起点。
         * 关键：只认「当前对象顶层」的 key，跳过嵌套对象里的同名 key。
         * 否则 obj(it, "album") 里嵌套的 name 会被 str(it,"name") 误取。
         */
        private static int valueStart(String s, String key, int from) {
            if (s == null) return -1;
            int i = from;
            if (i < 0) i = 0;
            // 跳过最外层的开括号
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
            if (i < s.length() && (s.charAt(i) == '{' || s.charAt(i) == '[')) i++;
            int depth = 0;
            boolean inStr = false;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (inStr) {
                    if (c == '\\') { i += 2; continue; }
                    if (c == '"') inStr = false;
                    i++;
                    continue;
                }
                if (c == '"') {
                    // 读到字符串，若是顶层 key 就看紧跟的值
                    int end = stringEnd(s, i);
                    if (depth == 0) {
                        String k = s.substring(i + 1, end);
                        if (k.equals(key)) {
                            int j = end + 1;
                            while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
                            if (j < s.length() && s.charAt(j) == ':') {
                                j++;
                                while (j < s.length() && Character.isWhitespace(s.charAt(j))) j++;
                                return j;
                            }
                        }
                    }
                    i = end + 1;
                    continue;
                }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') {
                    depth--;
                    if (depth < 0) return -1;
                }
                i++;
            }
            return -1;
        }

        /** 返回字符串结束引号位置（跳过转义） */
        private static int stringEnd(String s, int startQuote) {
            int i = startQuote + 1;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == '\\') { i += 2; continue; }
                if (c == '"') return i;
                i++;
            }
            return s.length() - 1;
        }

        static String str(String s, String key) {
            String raw = strRaw(s, key);
            return raw == null ? null : unescape(raw);
        }

        static String strRaw(String s, String key) {
            int i = valueStart(s, key, 0);
            if (i < 0 || i >= s.length() || s.charAt(i) != '"') return null;
            int j = i + 1;
            StringBuilder b = new StringBuilder();
            while (j < s.length()) {
                char c = s.charAt(j);
                if (c == '\\') { b.append(c); if (j + 1 < s.length()) b.append(s.charAt(j + 1)); j += 2; continue; }
                if (c == '"') break;
                b.append(c);
                j++;
            }
            return b.toString();
        }

        static long longVal(String s, String key) {
            int i = valueStart(s, key, 0);
            if (i < 0 || i >= s.length()) return 0;
            int j = i;
            if (s.charAt(j) == '-') j++;
            while (j < s.length() && Character.isDigit(s.charAt(j))) j++;
            if (j == i) return 0;
            try { return Long.parseLong(s.substring(i, j)); } catch (Exception e) { return 0; }
        }

        static String obj(String s, String key) { return block(s, key, '{', '}'); }
        static String arr(String s, String key) { return block(s, key, '[', ']'); }

        private static String block(String s, String key, char open, char close) {
            int i = valueStart(s, key, 0);
            if (i < 0 || i >= s.length() || s.charAt(i) != open) return null;
            int depth = 0;
            boolean inStr = false;
            for (int j = i; j < s.length(); j++) {
                char c = s.charAt(j);
                if (inStr) {
                    if (c == '\\') { j++; continue; }
                    if (c == '"') inStr = false;
                    continue;
                }
                if (c == '"') { inStr = true; continue; }
                if (c == open) depth++;
                else if (c == close) {
                    depth--;
                    if (depth == 0) return s.substring(i, j + 1);
                }
            }
            return null;
        }

        static List<String> splitArray(String arrText) {
            List<String> out = new ArrayList<>();
            if (arrText == null || arrText.length() < 2) return out;
            int i = arrText.indexOf('[');
            if (i < 0) return out;
            i++;
            while (i < arrText.length()) {
                char c = arrText.charAt(i);
                if (c == ']') break;
                if (c == ',' || Character.isWhitespace(c)) { i++; continue; }
                int start = i;
                int depth = 0;
                boolean inStr = false;
                int next = -1;
                for (int j = i; j < arrText.length(); j++) {
                    char d = arrText.charAt(j);
                    if (inStr) {
                        if (d == '\\') { j++; continue; }
                        if (d == '"') inStr = false;
                        continue;
                    }
                    if (d == '"') { inStr = true; continue; }
                    if (d == '{' || d == '[') depth++;
                    else if (d == '}' || d == ']') {
                        if (d == ']' && depth == 0) { next = j; break; }
                        depth--;
                        if (depth == 0) { out.add(arrText.substring(start, j + 1)); next = j + 1; break; }
                    }
                }
                if (next < 0) break;
                i = next;
            }
            return out;
        }

        static String unescape(String s) {
            if (s == null || s.indexOf('\\') < 0) return s;
            StringBuilder b = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '\\' || i + 1 >= s.length()) { b.append(c); continue; }
                char n = s.charAt(++i);
                switch (n) {
                    case 'n': b.append('\n'); break;
                    case 'r': b.append('\r'); break;
                    case 't': b.append('\t'); break;
                    case 'b': b.append('\b'); break;
                    case 'f': b.append('\f'); break;
                    case '"': b.append('"'); break;
                    case '\\': b.append('\\'); break;
                    case '/': b.append('/'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            try {
                                b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                                i += 4;
                            } catch (Exception e) { b.append("\\u"); }
                        } else b.append("\\u");
                        break;
                    default: b.append(n);
                }
            }
            return b.toString();
        }
    }
}
