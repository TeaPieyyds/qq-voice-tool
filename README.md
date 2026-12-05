# 语音球 · QQ 语音替换工具

把任意音频变成 QQ 里能直接播放的语音消息 —— 保留原录音的文件名，一键替换。
**悬浮球操作**，不用开电脑，顺手还能直接在手机里搜歌。

> **当前版本：[v3.33](https://github.com/TeaPieyyds/qq-voice-tool/releases/latest)**
> 签名证书 SHA-256：`bcfb3350cf10e3524cb59714d51f0f165d5bc10391acadec67572375233ad79a`

---

## 一句话流程

```
QQ 里按住说话滑到「转文字」（先别发送，卡住这个录音）
   ↓
点悬浮球 → 选音频（或在线搜歌）→ 点替换
   ↓
回 QQ 试听 → 满意再发送
```

---

## 功能

### 本地音频替换
- 从手机里选任意音频（wav / mp3 / flac / ogg / m4a）
- 自动转 24k 单声道，塞进 QQ 的语音槽位
- 保留原文件名，QQ 无感知
- 原文件自动备份到 `Download/QQ语音备份/<时间戳>/`

### 在线音乐（重点）
- **搜歌**：直接搜网易云，带封面、歌手、专辑、时长
- **试听**：点一下就能听，不用下载
- **热歌榜**：热歌榜 / 飙升榜 / 新歌榜 / 原创榜，四榜随时切
- **网易云登录**：扫码登录后音质升到 **320k**，VIP 歌也能下
- **智能拦截**：VIP 歌如果只能拿到试听片段，会提示「无法下载完整版」，不会塞半首歌进去

### 悬浮球
- 屏幕上飘一颗球，拖动可移动
- 轻点打开面板，不挡 QQ 输入
- 面板可以调大小

---

## 安装

### 1. 下载

去 [Releases](https://github.com/TeaPieyyds/qq-voice-tool/releases/latest) 下载 `app-signed.apk`

### 2. 装 Shizuku

本工具靠 Shizuku 拿到写 QQ 目录的权限，**不需要 root**。

1. 装 [Shizuku](https://github.com/RikkaApps/Shizuku/releases)
2. 手机连 **Wi-Fi**
3. 设置 → 开发者选项 → 打开 **无线调试**
4. 点「使用配对码配对设备」，记下 6 位数字
5. 打开 Shizuku →「配对」→ 输入数字 → 回主界面点「**启动**」

> 用数据线启动也行，但**一拔线服务就没了**（部分机型）。要拔线用，请走无线调试。

### 3. 授权

打开「语音球」→ 授予「**显示在其他应用上层**」→ 屏幕上出现一颗球

---

## 使用

### 替换语音

1. **在 QQ 里按住说话**，说完把手指滑到「**转文字**」再松手
   - 这一步只是让 QQ 生成一条语音缓存，**先不要真的发出去**
2. **轻点悬浮球** → 打开面板
3. **从本地选一个音频**，或**在线搜歌**点「用这个」
4. 等它转完（出现参数和试听）
5. 列表里**已自动选中最新那条录音**（带绿色「最新」标签）
6. 点底部 **「替换并发送」**
7. **回 QQ 点那条语音试听**，满意再点发送

### 在线搜歌

1. 点悬浮球 → 点「搜歌」
2. **不输入任何东西**：默认显示热歌榜（可切飙升/新歌/原创）
3. **输入关键词**：榜单收起，显示搜索结果，带分页
4. **点一行** = 试听，**点「用这个」** = 下载并替换
5. 点「网易云未登录」可以扫码登录，**登录后音质升 320k**

---

## 注意事项

**关于录音**
- 录音只是拿一个「能发送的位置」，**气泡上的秒数只是显示值**，音频会完整播放
- 录 1 秒也能塞 30 秒，不需要为对齐时长去录长语音
- 唯一真正的限制是 **QQ 单条语音 60 秒上限**，超过可能被截断
- QQ 只能发送**最新录的那一条**，所以顺序不能反：先录，再替换

**关于 Shizuku**
- 手机**重启后** Shizuku 服务会停，要重新打开一次
- 「配对」只需一次，之后都是打开开关点一下启动
- 授权是持久的，不用每次点「允许」
- 状态显示「未运行」→ 打开 Shizuku 点「启动」

**关于兼容性**
多 QQ 账号、应用分身、QQ 国际版/极速版、跨天（`202610/19` → `202610/20`）都已自动处理。
机型路径特殊时，面板里可以手动填 QQ 号和目录，留空则回到自动查找。

---

---

## 原理解析

想改代码或者好奇它到底怎么做到的，看这里。

### 核心思路：QQ 的语音就是普通文件

QQ 发语音时，会先把录音写成一个文件：
```
/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/QQ_ptt/<QQ号>/<年月>/stream_2026xxxx.mp4
```
带 `.mp4` 后缀（其实是 AAC/AMR 音频），发出去之前这个文件已经在磁盘上了。

**所以思路很简单：**
```
QQ 先录一条占位语音（让它在磁盘上生成这个"槽位"）
   ↓
把我们的音频按 QQ 的格式重新编码，覆盖这个文件
   ↓
回 QQ 点试听 —— QQ 读到的就是我们的音频
   ↓
确认没问题再点发送
```

### 音频格式：为什么必须是 24k 单声道

QQ 语音认的格式：
```
采样率：24000 Hz（24kHz）
声道：单声道
编码：AAC（装在 mp4 容器里）
```

我们自己选的音频可能是 44.1k 立体声 mp3、48k flac 各种格式，所以必须转换：

```
原始音频（任意格式）
   ↓ 解码
PCM 数据
   ↓ 混音： (L + R) × 0.5  → 单声道
   ↓ 重采样： 任意采样率 → 24000 Hz
   ↓ 编码： AAC
   ↓ 封装： MP4
可以直接覆盖 QQ 的 ptt 文件
```

混音公式 `(L+R)×0.5` 而不是简单取左声道，是为了不丢右声道的音量——立体声里右边可能有声音，直接丢会缺一半。

### 为什么要保留原文件名

QQ 内部会给这条语音记账（消息 ID ↔ 文件路径）。如果换个新文件名，QQ 会找不到，表现为「语音发送失败」。

所以工具的做法是：
```
备份原文件 → 用新数据覆盖同名文件 → 文件名不变
```

备份位置：
```
Download/QQ语音备份/<时间戳>/stream_2026xxxx.mp4
```
出问题了可以回滚。

### 写入权限：为什么需要 Shizuku

`Android/data/com.tencent.mobileqq/` 是 QQ 的私有目录，Android 11 之后普通应用连看都看不到。

三条路：
| 方式 | 需要 | 问题 |
|---|---|---|
| Root | 解锁 + 刷机 | 门槛太高 |
| 系统签名 | 改 ROM | 不现实 |
| **Shizuku** | 开发者选项 | ✅ 最现实 |

Shizuku 的本质是**通过 ADB 调试协议拿到 shell 用户权限**，然后用这个身份去调用系统的 `File API`。它的权限比普通 App 高，但比 root 低——刚好够读写 `Android/data`。

工具里所有文件操作都走 Shizuku 的 `IUserService`，不碰 root。

### 悬浮球是怎么常驻的

```java
// 一个前台服务，挂一个系统级悬浮窗
WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
    size, size,
    TYPE_APPLICATION_OVERLAY,     // ← 能盖在所有应用上面
    FLAG_NOT_FOCUSABLE,           // ← 不抢输入焦点
    PixelFormat.TRANSLUCENT
);
wm.addView(ball, lp);
```

`FLAG_NOT_FOCUSABLE` 很关键：**它让悬浮球不抢焦点，所以你在 QQ 里还能正常打字**。

面板也是同一个原理，但面板里嵌了个 WebView 来渲染界面（所以样式改起来方便）。

### 在线音乐是怎么接的

网易云网页版用的是**非官方 JSON 接口**，工具直接调：

| 功能 | 接口 |
|---|---|
| 搜索 | `POST /api/search/get/web?s=<关键词>` |
| 歌曲详情+封面 | `POST /api/song/detail?ids=[...]` |
| 播放地址 | `POST /api/song/enhance/player/url?id=<id>&br=320000` |
| 热歌榜 | `GET /api/playlist/detail?id=3778678` |
| 账号信息 | `POST /api/nuser/account/get` |
| 二维码 key | `GET /api/login/qrcode/unikey?type=1` |
| 扫码状态 | `POST /api/login/qrcode/client/login?key=<key>` |

**登录就靠一个 cookie**：扫码成功后接口会 `Set-Cookie` 回一个 `MUSIC_U=...`，把这个值存进本地，之后所有请求带上它就行。

带上 `MUSIC_U` 之后：
- 播放地址接口从 128k 变成 **320k**
- 原本返回 `url: null` 的 VIP 歌会返回真实地址

### 怎么判断 VIP 歌是不是只有试听片段

接口返回的 `data[0]` 里有两个关键字段：

```json
{
  "url": "https://...",
  "size": 1234567,
  "br": 320000,
  "time": 214000,          // 实际时长（毫秒）
  "freeTrialInfo": { ... } // ← 非 null 就是试听片段
}
```

工具的判断：
```java
// 判据1：freeTrialInfo 非空
if (freeTrialInfo != null) → 试听片段

// 判据2：时长对不上
if (返回时长 < 搜索结果时长 × 0.8) → 也是试听片段
```

两道都过了才真去下载，否则直接提示「这是 VIP 歌曲，只能听试听片段」。

### 网易云登录为什么要用 WebView

一开始想自己画二维码，但：
1. 手写 QR 编码器没有可信的验证手段（画歪了扫不出来）
2. 网易云**没有**提供「给我一张二维码图片」的接口，它的二维码是前端 JS 渲染的

最后选了最稳的路：**WebView 直接打开网易云官方登录页**，二维码由网易云自己画。

中间踩过一个坑：网易云的响应头里有
```
x-frame-options: sameorigin
```
**禁止被 iframe 嵌入**，所以必须用独立窗口打开（`WindowManager` 单独 addView），不能用 iframe。

登录成功后从 `CookieManager` 里读 `MUSIC_U`，存进 `SharedPreferences`。

### 项目结构

```
android/
├── AndroidManifest.xml
├── build.sh                手工构建脚本（不用 Gradle）
├── libs/                   Shizuku API
├── assets/www/index.html   面板全部界面（HTML+CSS+JS 单文件）
└── src/com/slk/voicehelper/
    ├── MainActivity.java   入口，申请悬浮窗权限
    ├── FloatService.java   前台服务，管悬浮球
    ├── Panel.java          面板主逻辑（窗口、WebView 桥、音频处理）
    ├── LocalServer.java    本地 HTTP 服务（给 WebView 供页面/音频）
    ├── MusicApi.java       网易云接口封装
    ├── PickActivity.java   文件选择器
    └── DebugHub.java       调试日志服务（长按顶栏 QQ 号开关）
```

**为什么不用 Gradle**：项目依赖很少（只有 Shizuku），手写 `build.sh` 反而更快——`javac → d8 → aapt2 → zipalign → apksigner`，10 秒出包，也方便在手机上直接构建。

---

## 隐私说明

- **不收集任何数据**
- 网易云 cookie 只存在本机 `SharedPreferences`
- 所有网络请求都是直接发往 `music.163.com`，没有中间服务器
- 音频处理全在本地完成，不上传

---

## 自己构建

不依赖 Gradle，手工构建，约 10 秒出包。

```bash
# 需要 Android SDK（platforms;android-34 + build-tools;34.0.0）和 JDK 17
cd android
./build.sh
```

产物在 `android/out/`。签名密钥在 `android/keys/`（详见 [SIGNING.md](android/SIGNING.md)）。

也可以用 GitHub Actions：推送到 `master` 会自动构建并发布 Release。
模板见 [CI-TEMPLATES.md](android/CI-TEMPLATES.md)。

---

## 许可证

[PolyForm Noncommercial License 1.0.0](LICENSE) —— 禁止商用，个人随意。

---

## 致谢

本项目是 [TheColt66/qq-voice-tool](https://github.com/TheColt66/qq-voice-tool) 的 fork，
已重构为悬浮球形态并加入在线音乐能力，仅保留 Android 端。