<div align="center">

<img src="docs/glint_banner.png" alt="掠影 · GlintTV v2.2.0 Banner" width="860" />

<br />
<br />

<img src="docs/glint_icon.png" alt="GlintTV Icon" width="80" />

<h1>掠影 · GlintTV</h1>

<p>
  <strong>浮光掠影 · 纯净直连私人影院</strong><br />
  <sub>为 Android TV 与电视盒子打造的 Noir Gallery / VisionOS 液态玻璃美学多仓直连点播播放器</sub>
</p>

<p>
  <a href="https://github.com/NotoChen/glint-tv/releases/latest">
    <img src="https://img.shields.io/badge/Release-v2.2.0-DFBE7D?style=for-the-badge&labelColor=0B0D13" alt="Release v2.2.0" />
  </a>
  <a href="#实机界面预览">
    <img src="https://img.shields.io/badge/Android%20TV-API%2021%2B-141822?style=for-the-badge&logo=android&logoColor=3DDC84" alt="Android TV API 21+" />
  </a>
  <a href="#下载与安装">
    <img src="https://img.shields.io/badge/ABI-arm32%20%7C%20arm64-141822?style=for-the-badge&logo=arm&logoColor=E5E7EB" alt="ABI arm32 | arm64" />
  </a>
  <a href="#技术架构">
    <img src="https://img.shields.io/badge/Player-Media3%201.1.1-141822?style=for-the-badge&logo=googleplay&logoColor=DFBE7D" alt="Media3 1.1.1" />
  </a>
  <a href="#技术架构">
    <img src="https://img.shields.io/badge/Kotlin-1.9%20%2B%20Coroutines-141822?style=for-the-badge&logo=kotlin&logoColor=C084FC" alt="Kotlin 1.9" />
  </a>
</p>

<p>
  <a href="#实机界面预览">实机预览</a> &nbsp;·&nbsp;
  <a href="#v220-视觉与体验焕新">v2.2.0 亮点</a> &nbsp;·&nbsp;
  <a href="#核心能力">核心能力</a> &nbsp;·&nbsp;
  <a href="#遥控器与大屏交互">遥控指南</a> &nbsp;·&nbsp;
  <a href="#下载与安装">下载安装</a> &nbsp;·&nbsp;
  <a href="#技术架构">技术架构</a> &nbsp;·&nbsp;
  <a href="#免责声明">免责声明</a>
</p>

</div>

---

## 实机界面预览

> 以下全部截自 **创维 Android 11 物理电视（1920×1080）** 真实运行画面：

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/home.jpg" alt="首页 · VisionOS 悬浮导航岛与纯黑影廊" />
      <br />
      <sub><strong>首页 · 悬浮液态玻璃导航岛与极简续播条</strong><br />纯黑 OLED 画布、动态径向电影光晕、全信息一体化海报与 52dp 右缘丝滑渐隐</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/detail.jpg" alt="详情 · 无边界全景实况试播舞台" />
      <br />
      <sub><strong>详情 · 无边框全景实况试播与秒级切源</strong><br />右上全景实时试播无缝羽化融进纯黑画布，首屏完整呈现直连源与相关推荐</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/search.jpg" alt="搜索 · VisionOS 独立悬浮控制岛与拼音联想" />
      <br />
      <sub><strong>搜索 · 独立悬浮控制岛与 0ms 拼音首字母联想</strong><br />左侧一体化集成键盘/最近搜索/扫码推片（零裁切），右侧 5×3 对称热播画廊</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/category.jpg" alt="分类 · 多维真分页选片" />
      <br />
      <sub><strong>分类 · 地区 / 题材 / 年份三行多维选片</strong><br />无框焦距信息流 + 热门最新/今年必看/高分经典/直连片库一键切换</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/player.jpg" alt="播放器 · 1080P 无缝全屏与 12dp 玻璃换源抽屉" />
      <br />
      <sub><strong>播放器 · Media3 零重解析全屏与 12dp 换源抽屉</strong><br />VisionOS 悬浮底栏、实时结束时间预估、自动净化源名表情与垃圾线路名</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/settings.jpg" alt="设置 · 双栏液态玻璃偏好中心" />
      <br />
      <sub><strong>设置 · 全高悬浮导览岛与分区珠宝色氛围光</strong><br />12dp 策略瓦片、全源并发测速、WebDAV 云同步与原生 GitHub OTA 升级</sub>
    </td>
  </tr>
</table>

---

## v2.2.0 视觉与体验焕新

- **全新「暗夜电影光圈 × 极光水晶飞燕」品牌视觉**：以「浮光掠影」为灵感重塑全套飞燕应用图标、Adaptive Icon、Android TV 宽屏启动横幅与应用内徽标，与全站暗黑影院质感浑然一体。
- **Noir Gallery / VisionOS 全站统一架构**：首页、搜索、详情、播放器、历史片单、设置中心与影人作品页 100% 统一为 **纯黑 `#050608` OLED 画布 + 独立悬浮液态玻璃控制岛 + 520ms 动态径向电影光晕**，并全面替换原生安卓灰色弹窗为液态玻璃确认框与快捷菜单。
- **全信息一体化海报排版**：每张 `16dp` 超椭圆海报直接完整呈现 **年份 · 语言、豆瓣评分、片名、国家 · 类型与更新状态**，聚焦触发双环博物馆高光边框与右侧 `52dp` 柔焦渐隐。
- **客厅遥控器 D-Pad 确定性闭环**：拦截首页、分类页与设置页边缘左键，100% 精准回流到当前激活分栏；搜索页键盘右列一键直达右侧海报墙。
- **全链路文本与片源净化**：自动剥离爬虫源名中的乱码表情（`💥🔥⚡`）、英文方括号及垃圾防骗线路名，同时彻底过滤裸评分重复备注。

---

## 为什么选择掠影

市面上的大屏聚合播放器往往充斥着**网盘扫码陷阱、预告片与电影解说水贴、枪版画质与插播广告**，界面也常停留在繁杂的表格按钮时代。**掠影 · GlintTV** 专注纯净点播观影，只坚持四件事：

| 维度 | 传统聚合播放器 | 掠影 · GlintTV v2.2.0 |
| :--- | :--- | :--- |
| **视觉与交互** | 表格按钮堆砌，焦点偏移，弹窗割裂 | **VisionOS 液态玻璃体系**：独立悬浮导览岛、纯黑 OLED + 径向电影光晕、全站统一玻璃弹窗与确定性 D-Pad 回流 |
| **内容纯净度** | 充斥网盘链、预告、解说、TC 枪版与插播广告 | **全链路净化引擎**：静态 + 运行时拉黑网盘、5 层过滤解说/预告/枪版、本地代理实时剔除 M3U8 广告 |
| **找片精准度** | 关键词混排，搜片易出衍生短剧，搜人名无果 | **相关性分层排序 + 0ms 离线/在线拼音首字母联想 + 影人作品反查 + 豆瓣真分页多维选片** |
| **大屏播放体验** | 试播切全屏二次解析，坏源卡死，遥控难操作 | **官方 Media3 零重解析无缝切全屏**、坏源/试看切片自动无感切源、按剧记忆片头片尾/倍速与结束时间 ETA |

---

## 核心能力

### 1. Noir Gallery / VisionOS 大屏美学
- **独立悬浮液态玻璃控制岛**：左侧窄轨导航支持在设置中自由隐藏不需要的频道（电影 / 剧集 / 综艺 / 动漫 / 短剧），界面只留常看内容。
- **纯黑 OLED + 动态电影氛围光晕**：实时提取聚焦海报主色并平滑过渡为低饱和珠宝色径向光晕，不发灰、不喧宾夺主。
- **零破损视觉兜底**：冷启动零白屏（含高质感启动动效与 Adaptive Icon）；海报缺失自动渲染暗色电影排版占位封面。

### 2. 全链路内容净化引擎
- **天生排斥网盘引擎**：静态规则过滤 + 播放线路清洗 + 运行时隐蔽网盘 Cookie 自学习拉黑，彻底告别扫码登录与失效盘链。
- **预告 / 电影解说 / 枪版（CAM / TC / TS）多重拦截**：覆盖站点源、分类栏、列表条目、剧集分片、豆瓣未上映数据与搜索联想词；存在高清源时自动剥离枪版源。
- **内置 M3U8 去插播广告代理**：本地 HTTP 代理实时解析切片流，精准剔除广告分片与规则命中片段。
- **短试看切片自动识别与切源**：结合豆瓣真实片长智能判定截断试看流，自动无缝切换至下一正片直连源。
- **隐形三方弹窗静默净化**：全局视图守卫自动屏蔽第三方爬虫注入的加载进度条浮层，同时保持底层插件正常初始化。

### 3. 精准寻片与多仓直连聚合
- **多仓透明兼容**：自动适配单仓 / 多仓 / 中文域名 / 伪装加密配置；同片跨仓聚合，按实测分辨率（4K / 1080P / 720P）与实时测速延迟智能排序。
- **相关性精准搜索**：自动区分「精准匹配」与「全部相关」，压降标题党衍生短剧；支持 0ms 离线 + 在线拼音首字母联想（如输入 `QYN` / `LLDQ` 直达中文片名）。
- **影人作品全反查**：详情页点击任意导演 / 主演胶囊，或直接搜索人名，即可进入专属影人作品墙（支持代表作 / 高分 / 最新排序）。
- **豆瓣全库选片与榜单**：分类页支持地区 / 题材 / 年份 / 排序真分页筛选；首页精简为极简继续观看条 + 热映电影 / 热播剧集 / 综艺 / 动漫 / 短剧多维画廊。

### 4. 影院级播放内核（AndroidX Media3）
- **详情试播 → 全屏无缝接力**：详情页无边框实况预览起播验证，点击全屏直接复用已解析链路，零重解析秒进影院模式。
- **客厅听感与字幕深度定制**：内置硬件人声增强（`+4dB/+8dB`）、深夜动态压缩夜间模式（DRC）、影院白字/黄字字幕样式、字号与高度微调、弹幕透明度与行数调节。
- **按剧独立记忆与智能切源**：单键标记片头/片尾自动跳过、独立倍速记忆、定时睡眠、实时显示「预计 HH:mm 结束」；手动切源若遇坏源自动无感回滚至原可播源。
- **跨设备 WebDAV 云同步 & 局域网扫码控制台**：支持手机扫码免输入配仓、手机推片、虚拟遥控、上传外挂 `.srt/.ass/.vtt` 字幕及配置备份。

---

## 遥控器与大屏交互

| 场景 | 按键操作 | 触发效果 |
| :--- | :--- | :--- |
| **首页 / 分类 / 设置** | **最左列按 左键** | 精准回流至当前激活的左侧导航分栏（零误跳） |
| **任意海报卡** | **长按 OK / 菜单键** | 呼出 VisionOS 液态玻璃快捷菜单（立即播放 / 追剧收藏 / 标记已看 / 影人反查） |
| **全屏播放中** | **短按 左 / 右键** | 精准快退 / 快进 15 秒 |
| **全屏播放中** | **长按 左 / 右键** | 递进加速快进（`15s → 30s → 60s → 120s`），松手即落点 |
| **全屏播放中** | **上 / 下键 / 菜单键** | 呼出 VisionOS 悬浮底栏与 `12dp` 侧边抽屉（选集 / 换源 / 音轨字幕 / 播放设置） |
| **详情页** | **点击导演 / 主演胶囊** | 一键进入该影人专属作品墙 |

---

## 下载与安装

直接前往 [**GitHub Releases**](https://github.com/NotoChen/glint-tv/releases/latest) 下载对应架构的正式签名安装包（支持应用内「设置 → 关于掠影与更新」一键检查 OTA 升级）：

| 安装包 | 目标架构 | 适用设备推荐 |
| :--- | :--- | :--- |
| **`掠影_GlintTV_v2.2.0_release-arm32.apk`** | `armeabi-v7a` | **绝大多数 32 位安卓智能电视首选**（创维、海信、TCL、小米、雷鸟等） |
| **`掠影_GlintTV_v2.2.0_release-arm64.apk`** | `arm64-v8a` | 纯 64 位 Android TV、新一代旗舰电视盒子、Google TV 与模拟器 |

### 本地编译构建
需要 **JDK 17** 与 **Android SDK (`compileSdk 33`)**：

```bash
# 1. 运行核心引擎单元测试
./gradlew :app:testJava64DebugUnitTest

# 2. 编译 32 位与 64 位 Release APK
./gradlew :app:assembleJava32Release :app:assembleJava64Release
```

构建产物输出路径：
- `app/build/outputs/apk/java32/release/掠影_GlintTV_v2.2.0_release-arm32.apk`
- `app/build/outputs/apk/java64/release/掠影_GlintTV_v2.2.0_release-arm64.apk`

### Release 正式签名配置（本地隔离，不入库）
请在本地创建 `~/env/keys/glinttv.properties`（或通过环境变量 `GLINT_KEYSTORE_PATH` / `GLINT_KEYSTORE_PASS` / `GLINT_KEY_ALIAS` / `GLINT_KEY_PASS` 传入）：

```properties
storeFile=/path/to/glinttv.jks
storePassword=your_store_password
keyAlias=glinttv
keyPassword=your_key_password
```

---

## 技术架构

```mermaid
flowchart LR
    UI["VisionOS TV UI 层<br/>悬浮液态玻璃岛 · 纯黑 OLED · 径向电影光晕"] --> Catalog["聚合与净化引擎<br/>去网盘 · 去解说/预告/枪版 · 相关性排序"]
    Catalog --> Douban["豆瓣元数据与榜单<br/>片长 · 评分 · 影人反查 · 多维选片"]
    Catalog --> Spider["爬虫运行时<br/>:catvod (Jar/Dex) · :quickjs (JS)"]
    Spider --> Health["测速与健康评分<br/>画质优选 · 试看检测 · 无感回退"]
    Health --> Proxy["本地伴侣引擎<br/>M3U8 去广告代理 · 扫码 Web 控制台"]
    Proxy --> Player["AndroidX Media3 1.1.1<br/>无缝全屏 · 弹幕 · 字幕 · 人声/DRC · 按剧记忆"]
```

### 模块结构

```text
glint-tv/
├── app/                     # 掠影 · GlintTV 主应用（Kotlin + Media3 + Room + Glide + NanoHTTPD）
│   ├── core/catalog/        # 豆瓣片库、搜索相关性评分引擎、0ms 拼音联想、全网聚合服务
│   ├── core/config/         # 多仓配置解码、天生排斥网盘引擎（静/动态过滤）
│   ├── core/player/         # M3U8 去插播广告本地代理、音频增强与片头片尾跳过
│   ├── core/danmaku/        # 全网弹幕匹配与多候选源管理
│   ├── core/health/         # 源测速与可用性健康评分
│   ├── core/spider/         # CatVod / QuickJS 爬虫调度与弹窗守卫
│   ├── core/sync/           # WebDAV 跨电视云备份与恢复
│   ├── core/update/         # GitHub Releases 原生 ABI 匹配与 OTA 升级
│   └── ui/                  # Noir Gallery / VisionOS 全站界面（首页、分类、详情、搜索、播放器、片单、设置、影人）
├── catvod/                  # 解耦的 CatVod Jar/JS 爬虫运行时与网络桥接模块
├── quickjs/                 # QuickJS 轻量 JS 引擎（arm64-v8a & armeabi-v7a）
└── docs/                    # 品牌图标/横幅资产与创维实机界面预览
```

---

## 免责声明

> 本项目仅为开源本地视频播放器与大屏客户端框架，**不内置、不提供、也不托管任何影视源、仓库接口或受版权保护的媒体内容**。
>
> 所有第三方数据接口与配置均由用户在本地自行添加与维护，请严格遵守所在国家与地区的法律法规，仅限个人学习、界面设计与技术研究使用。
