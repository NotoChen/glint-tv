<div align="center">

<img src="docs/glint_banner.png" alt="掠影 · GlintTV" width="880" />

<br />
<br />

<img src="docs/glint_icon.png" alt="GlintTV Icon" width="78" />

<h1>掠影 · GlintTV</h1>

<p>
  <strong>浮光掠影 · 纯净直连私人影院</strong><br />
  <sub>为 Android TV 与客厅大屏精雕细琢的 Noir Gallery / VisionOS 液态玻璃多仓直连点播播放器</sub>
</p>

<p>
  <a href="https://github.com/NotoChen/glint-tv/releases/latest">
    <img src="https://img.shields.io/github/v/release/NotoChen/glint-tv?style=for-the-badge&label=Release&color=DFBE7D&labelColor=0D1017" alt="Latest Release" />
  </a>
  <a href="#快速上手">
    <img src="https://img.shields.io/badge/Android%20TV-API%2021%2B-141822?style=for-the-badge&logo=android&logoColor=3DDC84" alt="Android TV API 21+" />
  </a>
  <a href="#快速上手">
    <img src="https://img.shields.io/badge/ABI-arm32%20%7C%20arm64-141822?style=for-the-badge&logo=arm&logoColor=E5E7EB" alt="ABI arm32 | arm64" />
  </a>
  <a href="#发烧级播放与声画引擎">
    <img src="https://img.shields.io/badge/Player-Media3%201.1.1-141822?style=for-the-badge&logo=googleplay&logoColor=DFBE7D" alt="AndroidX Media3" />
  </a>
  <a href="#技术架构与工程特性">
    <img src="https://img.shields.io/badge/Kotlin-Coroutines%20%2B%20Room-141822?style=for-the-badge&logo=kotlin&logoColor=C084FC" alt="Kotlin" />
  </a>
</p>

<p>
  <a href="#实机界面一览">界面一览</a> &nbsp;·&nbsp;
  <a href="#快速上手">快速上手</a> &nbsp;·&nbsp;
  <a href="#大屏视觉与交互美学">视觉美学</a> &nbsp;·&nbsp;
  <a href="#全链路净化与多仓寻源">多仓净化</a> &nbsp;·&nbsp;
  <a href="#发烧级播放与声画引擎">播放内核</a> &nbsp;·&nbsp;
  <a href="#生态互联与伴侣控制台">生态互联</a> &nbsp;·&nbsp;
  <a href="#遥控器操作速查">遥控指南</a> &nbsp;·&nbsp;
  <a href="#技术架构与工程特性">技术架构</a> &nbsp;·&nbsp;
  <a href="#免责声明">免责声明</a>
</p>

</div>

---

## 为什么是掠影

大多数电视点播壳应用要么停留在堆砌列表与按钮的旧式界面，要么充斥着**网盘扫码陷阱、枪版资源、电影解说、插播广告、坏源卡死与第三方爬虫乱弹浮层**。

**掠影 · GlintTV** 是一款从零围绕**客厅 3 米视距与纯遥控器体验**打造的开源 Android TV 点播客户端。它把 **VisionOS / Apple TV+ 级的暗黑画廊视觉** 与 **60+ 个自研底层引擎模块**（无感预防性后台切源、M3U8 本地去广告、缓冲斜率监控、硬件人声增强与深夜 DRC、自动帧率 AFR、离线拼音联想、独立进程爬虫沙盒、WebDAV 云同步与扫码 Web 控制台）融为一体，让大屏找片、起播与追剧真正做到省心、纯净、高级。

---

## 实机界面一览

> 以下全部截自 **Android 11 物理智能电视（1920×1080）** 真实运行画面：

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/home.jpg" alt="首页 · 悬浮导航岛与纯黑画廊" />
      <br />
      <sub><strong>首页 · 悬浮液态玻璃导览岛与极简续播条</strong><br />纯黑 OLED 画布、动态电影氛围光晕、全信息一体化海报与右缘柔焦渐隐</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/detail.jpg" alt="详情 · 全景实况预览与多仓选源" />
      <br />
      <sub><strong>详情 · 无边界全景实况试播与秒级选源</strong><br />右上实时试播无缝羽化融进画布，首屏直达多仓源、7 列选集与相关推荐</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/search.jpg" alt="搜索 · 悬浮控制岛与拼音联想" />
      <br />
      <sub><strong>搜索 · 独立悬浮控制岛与 0ms 拼音首字母联想</strong><br />左侧一屏集成键盘/历史/扫码推片（零滚动零裁切），右侧 5×3 对称画廊</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/category.jpg" alt="分类 · 多维真分页选片" />
      <br />
      <sub><strong>分类 · 地区 / 题材 / 年份多维真分页选片</strong><br />热门最新、今年必看、高分经典、直连片库随心切换，焦点即时预览全貌</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/player.jpg" alt="播放器 · 1080P 全屏与 12dp 换源抽屉" />
      <br />
      <sub><strong>播放 · 零重解析全屏与 12dp 玻璃换源抽屉</strong><br />悬浮底栏、实时结束时间预估、人声增强/夜间 DRC、字幕时间轴与极客统计</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/settings.jpg" alt="设置 · 双栏液态玻璃偏好中心" />
      <br />
      <sub><strong>设置 · 全高悬浮导览岛与分区氛围光</strong><br />全源并发测速、播放/声画策略、频道定制、WebDAV 云同步与原生 OTA</sub>
    </td>
  </tr>
</table>

---

## 快速上手

### 1. 下载安装
前往 [**GitHub Releases**](https://github.com/NotoChen/glint-tv/releases/latest) 下载对应架构的正式签名 APK，通过 U 盘、ADB 或电视文件管理器安装：

| 安装包后缀 | 目标架构 | 适用设备 |
| :--- | :--- | :--- |
| **`*-arm32.apk`** | `armeabi-v7a` | **绝大多数 32 位安卓智能电视首选**（创维、海信、TCL、小米、雷鸟等） |
| **`*-arm64.apk`** | `arm64-v8a` | 纯 64 位 Android TV、新一代旗舰盒子、Google TV 与 64 位模拟器 |

> 后续可直接在应用内 **设置 → 关于掠影与更新** 一键检查新版本、自动匹配架构并拉起安装器升级。

### 2. 三十秒扫码配仓
1. 打开左侧悬浮栏底部的 **设置** → **控制台与云同步**（或 **影视仓库与测速**）。
2. 手机与电视连接同一 Wi-Fi，扫码打开内置局域网 Web 控制台。
3. 粘贴你的 CatVod 单仓/多仓链接并保存，或点击 **一键全源测速**，即可自动完成多仓清洗与高速源排序。

---

## 核心功能全景

### 大屏视觉与交互美学
- **纯黑 OLED + 动态径向电影光晕（`AmbientColorExtractor`）**：采用深邃 `#050608` OLED 画布，焦点落到任意影片或设置分栏时，以极低内存开销采样主色调，平滑晕染 520ms 柔和珠宝色氛围光。
- **全站统一悬浮液态玻璃体系**：首页窄轨岛、搜索命令岛、片单管理岛、双栏设置岛、播放器悬浮底栏与液态玻璃确认弹窗/快捷菜单贯穿全站。
- **全信息一体化海报**：每张 `16dp` 超椭圆海报同框展示 **年份 · 语言、豆瓣评分、片名、国家 · 类型与更新/已看状态**，搭配双环聚焦边框与 `52dp` 右缘丝滑渐隐。
- **客厅视距与遥控器工程**：支持标准 / 舒适大字 / 客厅超大字三档全局字号缩放；首页、分类与设置页最左列按左键确定性回流当前激活分栏；同时兼容红外遥控、蓝牙遥控、飞鼠与鼠标操作。
- **零破损兜底**：冷启动暗色品牌过渡零白屏；海报缺失自动渲染暗色电影排版占位封面。

### 全链路净化与多仓寻源
- **全格式多仓兼容（`ConfigDecoder` / `MultiRepoManager`）**：透明支持单仓、多仓、中文域名（自动 Punycode）、图片伪装与 Base64/AES 加密配置，自动执行跨仓站点去重（`SiteDeduplicator`）。
- **原生排斥网盘引擎（`PanFilter`）**：静态站点拦截 + 播放线路清洗 + 运行时隐蔽网盘 Cookie 自学习拉黑，彻底告别扫码盘链；支持在播放抽屉一键手动屏蔽坏源或随时清空黑名单。
- **5 层低质内容拦截**：从源、分类、片单、剧集、未上映条目到搜索联想全链路过滤 **CAM / TC / TS 枪版、预告片与电影解说**；存在高清源时自动剥离枪版源；另提供 **家庭纯净模式** 一键过滤惊悚/限制级内容。
- **文本洁癖净化**：自动剥离爬虫源名里的杂乱表情符号（`💥🔥⚡`）、英文方括号及「免费分享/防失联」类垃圾线路名。
- **精准相关性搜索与 0ms 拼音联想（`SearchRelevanceEngine` / `PinyinSearchHelper`）**：输入拼音首字母（如 `QYN`、`LLDQ`）0ms 离线联想 + 在线中文补全；结果自动分层为「精准匹配 / 全部相关」压降标题党衍生短剧，寻源时自动剥离副标题并结合豆瓣别名二次兜底。
- **豆瓣全库选片与影人作品墙（`DoubanHotService` / `PersonActivity`）**：分类页支持地区 / 题材 / 年份 / 排序真分页筛选；详情页点击任意导演或主演胶囊直达影人作品墙（支持代表作 / 高分 / 最新排序）；自动跨仓归并多季多语言版本，剧集支持正倒序切换与 20 集分段快速定位。

### 发烧级播放与声画引擎
基于官方 **AndroidX Media3 `1.1.1`** 深度构建，内置 **18 个专项播放增强模块**：

| 维度 | 核心能力与自研模块 |
| :--- | :--- |
| **极速起播与预热** | 详情页全景试播 → 全屏零重解析无缝接力；内置媒体预热缓存（`WarmMediaCache` / `GlintMediaDataSource`）与下一集静默预解析 |
| **无感防卡顿切源** | 缓冲斜率实时监测（`BufferSlopeMonitor`），卡顿前后台静默解析并经 `MediaAdmissionGuard` 准入验证与源偏移对齐（`SourceOffsetCache`），在当前播放进度无感切入高速备用源；手动切坏源自动安全回滚 |
| **去广告与防假源** | 内置本地 **M3U8 实时去插播广告代理**（`M3u8AdFilterProxy`）；结合豆瓣真实片长与媒体头时长探测（`DurationReader`）自动跳过截断试看片与网盘提示短片 |
| **画质与帧率控制** | 智能硬解/软解切换、**4K 硬件直出通道（Tunneling）**、**自动帧率匹配（AFR, `FrameRateMatcher`）**、多档画面比例；支持一键拉起 **外部播放器**（VLC / Kodi / Nova / MX Player / mpv 等，`ExternalPlayerHelper`） |
| **客厅声学调校** | 硬件级 **人声增强（+4dB / +8dB）**、**深夜动态压缩夜间模式（DRC, `NightModeAudioController`）** 压制巨响突出对白、**音画延迟毫秒级校准（`AudioDelayProcessor`）** |
| **字幕与弹幕体系** | **在线外挂字幕搜索**（`OnlineSubtitleSearcher`）、GBK/Big5/UTF-8 编码自动探测防乱码（`SubtitleEncodingHelper`）、**字幕时间轴微调（`SubtitleTimeShifter`）**、样式/字号/底部高度定制；全网弹幕自动匹配、多候选切换与自定义 `danmu_api` 弹幕库 |
| **追剧与观影辅助** | 内嵌章节解析（`ChapterReader`）、在线/手动片头片尾自动跳过（`IntroSkipService`）、按剧独立记忆倍速（`PlaybackSpeedPolicy`）、睡眠定时、HUD 实时显示「**预计 HH:mm 结束**」、极客实时性能统计面板（分辨率/帧率/编码器/缓冲/网速/去广告片数）、观看至 95% 自动毕业归档及后台静默追剧更新提醒 |

### 生态互联与伴侣控制台
- **局域网 Web 伴侣控制台（`LocalWebServer`）**：无需安装手机 App，内置轻量 HTTP 服务（自动检测避让端口冲突，支持动态配对口令），手机扫码即可完成：
  - 多仓配置添加 / 启停 / 删除 / 刷新与一键全源测速
  - 手机打字推送电视搜索、直链（M3U8 / MP4）一键投屏播放
  - 大屏虚拟遥控器（播控、进度跳转、选集、音量）与实时正在播放状态同步
  - 上传本地 `.srt` / `.ass` / `.vtt` 外挂字幕即时挂载、配置自定义弹幕接口
  - 完整配置的 JSON 一键备份导出与恢复
- **WebDAV 跨电视云同步（`WebDavSyncManager`）**：支持坚果云 / Alist / 自建 NAS，多台电视一键上传/拉取同步观看历史、追剧收藏与仓库偏好。
- **Android TV 原生系统深度融合**：
  - **系统桌面「接下来观看（Watch Next）」通道（`WatchNextPublisher`）**：将正在追的影片同步至 Android TV / Google TV 桌面首页，开机一键续播。
  - **系统媒体会话（`PlayerMediaSessionHelper`）**：完美响应电视遥控器与蓝牙音频设备的原生播控按键。
- **内置原生 OTA 升级（`TvUpdateService`）**：直连 GitHub Releases 自动识别当前电视 `arm32` / `arm64` 架构，校验下载并拉起系统安装器。

---

## 遥控器操作速查

| 场景 | 按键操作 | 触发效果 |
| :--- | :--- | :--- |
| **首页 / 分类 / 设置** | **最左列按 左键** | 精准回到当前激活的左侧导航分栏（零焦点漂移） |
| **搜索键盘 / 历史** | **最右列按 右键** | 一键切入右侧海报墙选片 |
| **任意海报卡** | **长按 OK / 菜单键** | 呼出液态玻璃快捷菜单（立即播放 / 追剧收藏 / 标记已看 / 影人作品） |
| **全屏播放中** | **短按 左 / 右键** | 精准快退 / 快进 15 秒 |
| **全屏播放中** | **长按 左 / 右键** | 递进加速寻点（`15s → 30s → 60s → 120s`），松手即落点 |
| **全屏播放中** | **上 / 下键 / 菜单键** | 呼出悬浮底栏控制坞与选集、换源、音轨字幕、播放设置抽屉 |
| **详情页** | **点击导演 / 主演胶囊** | 一键进入该影人专属作品墙 |

---

## 技术架构与工程特性

### 稳定性与底层隔离设计
- **独立进程爬虫插件沙盒（`SpiderPluginService` / `ProtectedInitJar`）**：第三方 Jar/QuickJS 爬虫运行在隔离插件进程内，崩溃隔离不拖垮主应用并自动上报异常仓库预警；配合 `SpiderToastSilencer` 静默拦截三方插件注入的加载弹窗与提示。
- **现代网络与老电视兼容（`DohResolver` / `TlsCompat`）**：可选开启 DoH 加密 DNS 解析对抗域名劫持，内置 Android 5–11 老旧系统 TLS/SNI 兼容层。
- **原子级配置存储（`AtomicFileStore`）**：关键配置与缓存采用临时文件原子替换落盘，防止客厅电视直接拔电源造成数据损坏。
- **安全导航载荷存储（`NavigationPayloadStore`）**：大对象跨页传递走内存令牌存储，彻底杜绝 Android `TransactionTooLargeException` 崩溃。

### 系统架构流向

```mermaid
flowchart LR
    UI["VisionOS TV UI 层<br/>悬浮玻璃岛 · 纯黑 OLED · 径向光晕 · Watch Next"] --> Catalog["多仓聚合与净化引擎<br/>去网盘 · 去枪版/解说 · 0ms 拼音 · 相关性排序"]
    Catalog --> Douban["豆瓣元数据与片库<br/>评分 · 片长 · 影人墙 · 多维真分页"]
    Catalog --> Plugin["独立进程爬虫沙盒<br/>:catvod (Jar/Dex) · :quickjs (JS) · 弹窗守卫"]
    Plugin --> Health["并发测速与健康引擎<br/>实测分辨率 · 延迟评分 · 冷却预算"]
    Health --> Local["本地伴侣引擎 (NanoHTTPD)<br/>M3U8 去广告代理 · 扫码控制台 · WebDAV"]
    Local --> Player["AndroidX Media3 1.1.1<br/>预热缓存 · 斜率无感切源 · AFR · 人声/DRC · 字幕/弹幕"]
```

### 模块结构

<details>
<summary>点击展开完整仓库模块说明</summary>

```text
glint-tv/
├── app/                                # 主应用（Kotlin 1.9 + Coroutines + Media3 + Room + Glide + NanoHTTPD）
│   ├── core/catalog/                   # 豆瓣片库、搜索相关性评分、离线/在线拼音联想、多仓聚合服务
│   ├── core/config/                    # 多仓解码、网盘静/动态净化引擎、跨仓站点去重
│   ├── core/player/                    # M3U8 去广告、预热缓存、缓冲斜率无感切源、AFR、人声/DRC、音画延迟、字幕/章节/片头尾、外置播放器
│   ├── core/danmaku/                   # 全网弹幕自动匹配与多候选源管理
│   ├── core/health/                    # 全源并发测速与健康度评分
│   ├── core/net/                       # DoH 加密 DNS 解析与老旧 Android TLS 兼容
│   ├── core/server/                    # 局域网扫码 Web 伴侣控制台与本地代理服务
│   ├── core/spider/                    # 独立进程爬虫插件服务、生命周期守护与三方弹窗静默
│   ├── core/storage/                   # 原子文件存储与 WebDAV 跨电视云同步
│   ├── core/tv/                        # Android TV Watch Next 桌面频道集成
│   ├── core/update/                    # GitHub Releases 原生 ABI 匹配与 OTA 升级
│   └── ui/                             # 首页、分类、详情、搜索、播放器、片单、设置、影人页与通用视觉组件
├── catvod/                             # 解耦的 CatVod Jar/JS 爬虫运行时与网络桥接模块
├── quickjs/                            # 轻量 QuickJS 引擎（armeabi-v7a & arm64-v8a）
└── docs/                               # 品牌图标/横幅资产与创维实机预览截图
```

</details>

### 本地编译与签名

环境要求：**JDK 17** 与 **Android SDK (`compileSdk 33`)**。

```bash
# 1. 运行核心引擎单元测试
./gradlew :app:testJava64DebugUnitTest

# 2. 编译 32 位与 64 位 Release APK
./gradlew :app:assembleJava32Release :app:assembleJava64Release
```

构建产物输出在 `app/build/outputs/apk/java32/release/` 与 `app/build/outputs/apk/java64/release/`。

#### Release 正式签名配置（本地隔离，不入库）
请在本地创建 `~/env/keys/glinttv.properties`（或通过环境变量 `GLINT_KEYSTORE_PATH`、`GLINT_KEYSTORE_PASS`、`GLINT_KEY_ALIAS`、`GLINT_KEY_PASS` 传入）：

```properties
storeFile=/path/to/glinttv.jks
storePassword=your_store_password
keyAlias=glinttv
keyPassword=your_key_password
```

---

## 免责声明

> 本项目仅为开源本地视频播放器与大屏客户端框架，**不内置、不提供、也不托管任何影视源、仓库接口或受版权保护的媒体内容**。
>
> 所有第三方数据接口与配置均由用户在本地自行添加与维护，请严格遵守所在国家与地区的法律法规，仅限个人学习、界面设计与技术研究使用。
