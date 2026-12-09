<div align="center">

<img src="docs/glint_banner.png" alt="掠影 · GlintTV Banner" width="840" />

<br />
<br />

<img src="docs/glint_icon.png" alt="GlintTV Icon" width="76" />

<h1>掠影 · GlintTV</h1>

<p>
  <strong>浮光掠影 · 纯净直连私人影院</strong><br />
  <sub>为 Android TV 与电视盒子精雕细琢的 Apple TV 液态玻璃风格多仓直连聚合播放器</sub>
</p>

<p>
  <a href="#实机界面预览">
    <img src="https://img.shields.io/badge/Android%20TV-API%2021%2B-1E293B?style=for-the-badge&logo=android&logoColor=3DDC84" alt="Android TV API 21+" />
  </a>
  <a href="#构建与安装">
    <img src="https://img.shields.io/badge/ABI-arm64%20%7C%20arm32-1E293B?style=for-the-badge&logo=arm&logoColor=38BDF8" alt="ABI" />
  </a>
  <a href="#技术栈与模块结构">
    <img src="https://img.shields.io/badge/Player-Media3%201.1.1-1E293B?style=for-the-badge&logo=googleplay&logoColor=818CF8" alt="Media3" />
  </a>
  <a href="#技术栈与模块结构">
    <img src="https://img.shields.io/badge/Kotlin-1.9%20%2B%20Coroutines-1E293B?style=for-the-badge&logo=kotlin&logoColor=A78BFA" alt="Kotlin" />
  </a>
  <a href="https://github.com/NotoChen/glint-tv">
    <img src="https://img.shields.io/badge/Version-v2.1.0-0EA5E9?style=for-the-badge" alt="Version v2.1.0" />
  </a>
</p>

<p>
  <a href="#实机界面预览">界面预览</a> &nbsp;·&nbsp;
  <a href="#为什么选择掠影">设计理念</a> &nbsp;·&nbsp;
  <a href="#核心能力">核心能力</a> &nbsp;·&nbsp;
  <a href="#遥控器与大屏交互">遥控指南</a> &nbsp;·&nbsp;
  <a href="#技术架构">技术架构</a> &nbsp;·&nbsp;
  <a href="#构建与安装">编译构建</a> &nbsp;·&nbsp;
  <a href="#免责声明">免责声明</a>
</p>

</div>

---

## 实机界面预览

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/home.jpg" alt="首页 · 液态玻璃与多仓聚合" />
      <br />
      <sub><strong>首页 · 悬浮胶囊顶栏与高分聚合泳道</strong><br />液态玻璃顶栏、动态电影环境光 Hero 区、豆瓣片长/评分/语言统一视觉标签</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/category.jpg" alt="分类 · 全库多维选片" />
      <br />
      <sub><strong>分类 · 多维筛片与焦点信息条</strong><br />支持按地区 / 题材 / 年份 / 排序真分页筛选，遥控器焦点即时预览影片全貌</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/detail.jpg" alt="详情 · 小窗试播与跨仓测速" />
      <br />
      <sub><strong>详情 · 16:9 实时试播与影人反查</strong><br />跨仓测速毫秒排序、点击即小窗起播、可点击导演/主演胶囊反查作品集</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/search.jpg" alt="搜索 · 拼音联想与扫码推片" />
      <br />
      <sub><strong>搜索 · 拼音首字母联想与局域网推片</strong><br />精准匹配分层排序、影人作品聚合、手机扫码 9978 局域网秒推片名</sub>
    </td>
  </tr>
</table>

---

## 为什么选择掠影

市面上的大屏聚合播放器往往充斥着**网盘扫码陷阱、预告片与电影解说水贴、枪版画质与插播广告**，界面也常停留在繁杂的列表菜单时代。

**掠影 · GlintTV** 从零重构了大屏观影体验，只坚持四件事：

| 维度 | 传统聚合播放器 | 掠影 · GlintTV |
| :--- | :--- | :--- |
| **视觉与交互** | 表格按钮堆砌，焦点生硬，白屏冷启 | **Apple TV 液态玻璃体系**：悬浮胶囊顶栏、多层光学磨砂、斜向镜面焦点、暗色电影冷启动 |
| **内容纯净度** | 充斥网盘链、预告、解说、TC 枪版与插播广告 | **全链路净化引擎**：静态 + 动态剔除网盘、5 层过滤解说/预告/枪版、本地代理剔除 M3U8 广告 |
| **找片精准度** | 关键词模糊混排，搜片易出衍生短剧，搜人名无果 | **相关性分层排序 + 拼音首字母联想 + 影人作品反查 + 豆瓣多维选片与影史榜单** |
| **大屏播放体验** | 试播切全屏二次解析，坏源卡死，遥控器难操作 | **官方 Media3 零重解析无缝切全屏**、坏源/试看切片自动切源、按剧记忆片头片尾与倍速 |

---

## 核心能力

### 1. Apple TV 级液态玻璃美学
- **悬浮胶囊顶栏（Floating Pill Dock）**：支持在设置中自定义隐藏不需要的频道（电影 / 剧集 / 综艺 / 动漫 / 短剧），界面只留你常看的内容。
- **光学磨砂与微交互**：多层次暗色半透明材质、聚焦斜向镜面流光、自适应电影背景环境光晕，同时丝滑兼容电视遥控器 D-Pad 与鼠标指针。
- **零破损视觉兜底**：冷启动零白屏（含 Android 12+ 原生 Splash 适配与 Adaptive Icon）；海报裂图自动渲染高质感暗色电影排版占位封面。

### 2. 全链路内容净化引擎
- **天生排斥网盘引擎**：静态规则过滤 + 播放线路清洗 + 运行时隐蔽网盘 Cookie 自学习拉黑，彻底告别扫码登录与失效盘链。
- **预告 / 电影解说 / 枪版（CAM / TC / TS）多重拦截**：覆盖站点源、分类栏、列表条目、剧集分片、豆瓣未上映数据与搜索联想词；存在高清源时自动剥离枪版源。
- **内置 M3U8 去插播广告代理**：本地 `9978` HTTP 代理实时解析切片流，精准剔除广告分片与规则命中片段。
- **短试看切片自动识别与换源**：结合豆瓣真实片长智能判定试看截断流，自动无缝切换至下一正片直连源。
- **隐形三方弹窗静默净化**：全局视图守卫自动屏蔽第三方爬虫注入的加载进度条浮层，同时保持底层插件正常初始化。

### 3. 精准寻片与多仓直连聚合
- **多仓透明兼容**：自动适配单仓 / 多仓 / 中文域名 / 伪装加密配置；同片跨仓聚合，按画质（4K / 蓝光 / 1080P）与实时测速延迟智能排序。
- **相关性精准搜索**：自动区分「精准匹配」与「全部相关」，压降标题党衍生短剧；支持拼音首字母联想（如输入 `QYN` / `LLDQ` 直达中文片名）。
- **影人作品全反查**：详情页点击任意导演 / 主演胶囊，或直接搜索人名，即可浏览该影人完整代表作品集（带「参演作品 / 导演作品」标注）。
- **豆瓣全库选片与榜单**：分类页支持地区 / 题材 / 年份 / 排序真分页筛选；首页内置「本周口碑电影榜」「豆瓣电影 Top 250」与「热映 / 热播」多维泳道，卡片统一展示评分、语言、片长与已看/更新角标。
- **跨仓别名兜底**：寻源自动剥离副标题并结合豆瓣别名进行二次检索，显著提升冷门佳作与续集命中率。

### 4. 影院级播放内核（AndroidX Media3）
- **详情试播 → 全屏无缝接力**：详情页 16:9 小窗实时起播验证，点击全屏直接复用当前渲染链路，零重解析秒进影院模式。
- **按剧独立记忆体系**：单键标记当前时间点为「片头」或「片尾」自动跳过、独立倍速记忆、睡眠定时（播完本集 / 30 分钟 / 60 分钟）。
- **弹幕与字幕深度定制**：自动匹配全网弹幕（可调透明度、字号、显示行数，支持手动切换候选弹幕源）；字幕支持字号与底部高度微调，并可局域网推送 `.srt` / `.vtt` / `.ass` 外挂字幕。
- **安全换源回退**：手动切换播放线路若遇坏源，自动无感回滚至原可播源并恢复播放进度。
- **智能续播与追剧提醒**：观看进度达 95% 自动从「继续观看」毕业归档；低频后台静默检测追剧收藏的新集更新。

---

## 遥控器与大屏交互

专为客厅遥控器盲操优化，减少多余层级跳转：

| 场景 | 按键操作 | 触发效果 |
| :--- | :--- | :--- |
| **任意海报卡** | **长按 OK / 确认键** | 呼出快捷菜单（立即播放 / 加入或取消追剧 / 标记已看） |
| **全屏播放中** | **短按 左 / 右键** | 精准快退 / 快进 15 秒 |
| **全屏播放中** | **长按 左 / 右键** | 递进加速快进（`15s → 30s → 60s → 120s`），松手即落点 |
| **全屏播放中** | **上 / 下键 / 菜单键** | 快速呼出选集、切源、倍速、跳过片头片尾、弹幕与字幕面板 |
| **详情页** | **点击导演 / 主演胶囊** | 一键反查该影人的全部参演 / 执导作品 |

---

## 9978 局域网伴侣控制台

无需安装任何手机端 App，电视与手机/电脑处于同一局域网时，扫码或浏览器访问 `http://<电视IP>:9978/` 即可使用内置 Web 控制台：

- **多仓源管理**：手机粘贴配置链接、一键添加/排序/启用或禁用多仓源
- **手机推片与投屏**：输入片名推送电视搜索，或直接推送 M3U8 / MP4 直链大屏播放
- **大屏虚拟遥控器**：播放/暂停、进度跳转、音量与切集控制
- **外挂字幕推送**：上传本地 `.srt` / `.vtt` / `.ass` 字幕即时挂载到当前影片
- **配置一键备份与恢复**：导出/导入 JSON 备份（含仓库列表、偏好设置、追剧与观看历史）

---

## 技术架构

```mermaid
flowchart LR
    UI["TV UI 层<br/>Liquid Glass · Leanback D-Pad"] --> Catalog["聚合与净化引擎<br/>去网盘 · 去解说/预告/枪版 · 相关性排序"]
    Catalog --> Douban["豆瓣元数据与榜单<br/>片长 · 评分 · 影人反查 · 多维选片"]
    Catalog --> Spider["爬虫运行时<br/>:catvod (Jar/Dex) · :quickjs (JS)"]
    Spider --> Health["测速与健康评分<br/>画质优选 · 试看检测 · 自动回退"]
    Health --> Proxy["本地 9978 引擎<br/>M3U8 去广告代理 · Web 控制台"]
    Proxy --> Player["AndroidX Media3 1.1.1<br/>无缝全屏 · 弹幕 · 字幕 · 按剧记忆"]
```

### 技术栈与模块结构

```text
glint-tv/
├── app/                     # 掠影 · GlintTV 主应用（Kotlin + Media3 + Room + Glide + NanoHTTPD）
│   ├── core/catalog/        # 豆瓣片库、搜索相关性评分引擎、拼音联想、全网聚合服务
│   ├── core/config/         # 多仓配置解码、天生排斥网盘引擎（静/动态过滤）
│   ├── core/player/         # M3U8 去插播广告本地代理
│   ├── core/danmaku/        # 全网弹幕匹配与多候选源管理
│   ├── core/health/         # 源测速与可用性健康评分
│   ├── core/spider/         # CatVod / QuickJS 爬虫调度与弹窗守卫
│   └── ui/                  # Apple TV 液态玻璃界面（首页、分类、详情、搜索、播放器、设置）
├── catvod/                  # 解耦的 CatVod Jar/JS 爬虫运行时与网络桥接模块
├── quickjs/                 # QuickJS 轻量 JS 引擎（arm64-v8a & armeabi-v7a）
└── docs/                    # 品牌视觉资产与实机界面预览
```

| 组件 | 选型 |
| :--- | :--- |
| 语言与异步 | Kotlin 1.9 + Coroutines |
| 媒体播放器 | 官方 AndroidX Media3 `1.1.1` (ExoPlayer + HLS + DASH) |
| 本地持久化 | AndroidX Room `2.5.2` + SharedPreferences |
| 图片加载 | Glide `4.16.0` + OkHttp3 集成 |
| 局域网服务与代理 | NanoHTTPD (端口 `9978`) |
| 脚本与扩展运行时 | 解耦 `:catvod` + `:quickjs` |

---

## 构建与安装

### ABI 选型建议
- **`java32Release` (`armeabi-v7a`)**：推荐用于绝大多数主流 32 位安卓智能电视（如创维、海信、TCL、小米等 32 位系统电视），兼容性最高。
- **`java64Release` (`arm64-v8a`)**：适用于纯 64 位 Android TV 系统、新一代旗舰电视盒子及 Google TV 设备。

### 环境要求与编译命令
需要 **JDK 17** 与 **Android SDK (`compileSdk 33`)**：

```bash
# 1. 运行核心引擎单元测试
./gradlew :app:testJava64DebugUnitTest

# 2. 编译 32 位与 64 位 Release APK
./gradlew :app:assembleJava32Release :app:assembleJava64Release
```

构建产物输出路径：
- `app/build/outputs/apk/java32/release/掠影_GlintTV_v2.1.0_release-arm32.apk`
- `app/build/outputs/apk/java64/release/掠影_GlintTV_v2.1.0_release-arm64.apk`

### Release 正式签名配置（本地隔离，不入库）
为保障密钥安全，本项目不内置任何签名证书或密码。请在本地创建 `~/env/keys/glinttv.properties`（或通过环境变量 `GLINT_KEYSTORE_PATH` / `GLINT_KEYSTORE_PASS` / `GLINT_KEY_ALIAS` / `GLINT_KEY_PASS` 传入）：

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
