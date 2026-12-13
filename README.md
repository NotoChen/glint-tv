<div align="center">

<img src="docs/glint_banner.png" alt="掠影 · GlintTV" width="880" />

<br />
<br />

<img src="docs/glint_icon.png" alt="GlintTV Icon" width="76" />

<h1>掠影 · GlintTV</h1>

<p>
  <strong>浮光掠影 · 纯净直连私人影院</strong><br />
  <sub>专为 Android TV 与客厅大屏打造的液态玻璃美学多仓直连点播播放器</sub>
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
  <a href="#架构与开发">
    <img src="https://img.shields.io/badge/Player-Media3-141822?style=for-the-badge&logo=googleplay&logoColor=DFBE7D" alt="AndroidX Media3" />
  </a>
  <a href="#架构与开发">
    <img src="https://img.shields.io/badge/Kotlin-Coroutines-141822?style=for-the-badge&logo=kotlin&logoColor=C084FC" alt="Kotlin" />
  </a>
</p>

<p>
  <a href="#界面一览">界面一览</a> &nbsp;·&nbsp;
  <a href="#快速上手">快速上手</a> &nbsp;·&nbsp;
  <a href="#核心体验">核心体验</a> &nbsp;·&nbsp;
  <a href="#遥控器指南">遥控指南</a> &nbsp;·&nbsp;
  <a href="#局域网伴侣控制台">扫码控制台</a> &nbsp;·&nbsp;
  <a href="#架构与开发">架构与开发</a> &nbsp;·&nbsp;
  <a href="#免责声明">免责声明</a>
</p>

</div>

---

## 简介

**掠影 · GlintTV** 是一款专注于**纯净点播观影**的开源 Android TV 客户端。

它针对客厅大屏和红外/蓝牙遥控器从零设计——采用纯黑 OLED 画布、悬浮液态玻璃导览岛与随海报联动的动态电影氛围光，并在底层整合了多仓直连聚合、网盘/枪版/解说/插播广告全链路过滤，以及基于 **AndroidX Media3** 的无缝影院播放内核，让大屏找片与观影回归纯粹。

---

## 界面一览

> 以下全部截自 **Android 11 物理智能电视（1920×1080）** 真实运行画面：

<table>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/home.jpg" alt="首页" />
      <br />
      <sub><strong>首页 · 悬浮导航岛与纯黑画廊</strong><br />极简继续观看条、全信息一体化海报与动态电影氛围光</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/detail.jpg" alt="详情页" />
      <br />
      <sub><strong>详情 · 全景实况预览与多仓选源</strong><br />右上无边框实时试播无缝融进画布，秒级衔接全屏播放</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/search.jpg" alt="搜索页" />
      <br />
      <sub><strong>搜索 · 悬浮控制岛与拼音联想</strong><br />左侧集成键盘、历史与扫码推片，支持首字母即时联想</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/category.jpg" alt="分类页" />
      <br />
      <sub><strong>分类 · 多维真分页选片</strong><br />按地区 / 题材 / 年份 / 榜单精准筛选，遥控焦点即时预览</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/screenshots/player.jpg" alt="播放器" />
      <br />
      <sub><strong>播放 · 悬浮控制坞与换源抽屉</strong><br />1080P/4K 硬解直出、实时结束时间预估、人声增强与夜间 DRC</sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/screenshots/settings.jpg" alt="设置中心" />
      <br />
      <sub><strong>设置 · 双栏偏好与云同步</strong><br />全源并发测速、频道自由定制、WebDAV 云备份与一键 OTA</sub>
    </td>
  </tr>
</table>

---

## 快速上手

### 1. 下载安装
前往 [**GitHub Releases**](https://github.com/NotoChen/glint-tv/releases/latest) 按设备架构下载对应的正式签名 APK，通过 U 盘或局域网传输安装到电视：

| 安装包后缀 | 架构 | 适用设备 |
| :--- | :--- | :--- |
| **`*-arm32.apk`** | `armeabi-v7a` | **绝大多数安卓智能电视首选**（创维、海信、TCL、小米、雷鸟等 32 位系统电视） |
| **`*-arm64.apk`** | `arm64-v8a` | 纯 64 位 Android TV、旗舰电视盒子、Google TV 与 64 位模拟器 |

> 安装完成后，后续可在应用内 **设置 → 关于掠影与更新** 中一键检测并安装新版本。

### 2. 配置片源仓库
1. 打开左侧悬浮栏底部的 **设置** → **影视仓库与测速**（或 **控制台与云同步**）。
2. 使用手机扫描屏幕二维码，在局域网网页中粘贴你的 CatVod 单仓或多仓配置链接，电视端自动拉取并清洗出可用直连源。
3. 点击 **一键全源测速**，系统将根据实测延迟与分辨率自动优选最快线路。

---

## 核心体验

### 克制的客厅大屏美学
- **纯黑 OLED + 动态电影光晕**：以深邃纯黑作为底色，焦点掠过任意海报时实时采样主色调，在背景晕染低饱和珠宝色径向光晕，沉浸不刺眼。
- **全信息一体化海报**：单张海报完整呈现 **年份 · 语言、豆瓣评分、片名、国家 · 类型与更新进度**，远距离浏览一目了然。
- **独立悬浮液态玻璃岛**：首页、搜索、片单与设置中心统一采用悬浮磨砂导览岛与玻璃确认弹窗，并支持按需隐藏不常看的频道。

### 纯粹直连，全链路净化
- **原生排斥网盘引擎**：静态规则过滤结合运行时隐蔽网盘 Cookie 自学习拉黑，自动屏蔽需要扫码登录的网盘线路。
- **枪版 / 预告 / 解说多重过滤**：自动识别并拦截 CAM/TC/TS 枪版、电影解说与未上映预告；存在高清直连源时自动隐藏低质源。
- **M3U8 去插播广告代理**：内置本地 HTTP 切片代理，实时识别并剔除流媒体中的插播广告分片。
- **异常试看自动切源**：结合影片真实片长自动判定截断试看流或坏源，无感切换至下一条高速直连源。

### 精准寻片与影人探索
- **多仓归并排序**：同名作品跨仓库自动聚合，综合实测画质（4K / 1080P / 720P）与响应延迟智能排序，自动净化源名中的杂乱符号与无效线路名。
- **离线 + 在线拼音首字母联想**：遥控器输入拼音首字母（如 `QYN`、`LLDQ`）即时弹出中文片名候选，并按精准匹配分层呈现搜索结果。
- **影人作品墙**：在详情页点击任意导演或主演胶囊，即可直达该影人的完整作品集，支持按代表作、高分或年份排序。
- **多维真分页选片**：支持按地区、题材、年份与热门/口碑/高分/直连片库组合筛选。

### 影院级播放内核（AndroidX Media3）
- **试播零重解析无缝切全屏**：详情页实时起播验证，点击全屏直接接管已解析链路，秒进影院模式。
- **客厅声画增强**：支持智能硬解、4K 直出通道（Tunneling）、自动帧率匹配（AFR）、硬件人声增强（`+4dB / +8dB`）与深夜动态压缩夜间模式（DRC）。
- **按剧独立记忆与智能体验**：单键标记并自动跳过片头/片尾、独立倍速记忆、睡眠定时、实时显示「预计结束时间」，以及手动切源失败自动回滚保护。
- **弹幕与外挂字幕**：自动聚合全网弹幕（支持字号/透明度/行数与换源），支持影院字幕样式调节及局域网推送 `.srt` / `.ass` / `.vtt` 外挂字幕。

---

## 遥控器指南

全站围绕电视遥控器盲操优化，边缘导航具备确定性回流：

| 场景 | 按键操作 | 效果 |
| :--- | :--- | :--- |
| **首页 / 分类 / 设置** | **最左列按 左键** | 精准回到当前激活的左侧导航分栏 |
| **搜索页键盘 / 历史** | **最右列按 右键** | 一键切入右侧海报墙选片 |
| **任意海报卡** | **长按 OK / 菜单键** | 呼出快捷菜单（立即播放 / 追剧收藏 / 标记已看 / 影人作品） |
| **全屏播放中** | **短按 左 / 右键** | 快退 / 快进 15 秒 |
| **全屏播放中** | **长按 左 / 右键** | 递进加速快进（`15s → 30s → 60s → 120s`），松手即落点 |
| **全屏播放中** | **上 / 下键 / 菜单键** | 呼出悬浮控制坞与选集、换源、音轨字幕、播放设置抽屉 |

---

## 局域网伴侣控制台

无需安装手机 App，只要手机或电脑与电视处于同一 Wi-Fi，扫码即可打开内置 Web 控制台：

- **扫码配仓**：粘贴或批量管理多仓接口，告别电视端艰难输网址
- **手机推片与投屏**：手机端输入片名推送电视检索，或直推 M3U8 / MP4 播放地址
- **虚拟遥控器**：支持播放/暂停、拖拽进度、切集与音量调节
- **外挂字幕上传**：直接上传本地 `.srt` / `.ass` / `.vtt` 字幕即时挂载
- **配置与跨设备同步**：支持 JSON 导出导入，并可配置 **WebDAV**（坚果云 / Alist / NAS）实现多台电视间历史与收藏云同步

---

## 架构与开发

```mermaid
flowchart LR
    UI["VisionOS TV UI<br/>悬浮玻璃岛 · 纯黑 OLED · 径向电影光晕"] --> Catalog["聚合与净化引擎<br/>去网盘 · 去枪版/解说 · 相关性排序"]
    Catalog --> Douban["元信息与片库<br/>评分 · 片长 · 影人作品 · 多维筛选"]
    Catalog --> Spider["爬虫运行时<br/>:catvod (Jar/Dex) · :quickjs (JS)"]
    Spider --> Health["健康测速引擎<br/>实测画质 · 试看识别 · 自动回退"]
    Health --> Proxy["本地伴侣服务<br/>M3U8 去广告代理 · 扫码控制台"]
    Proxy --> Player["AndroidX Media3<br/>无缝全屏 · 弹幕/字幕 · 声画增强 · 按剧记忆"]
```

### 目录结构

```text
glint-tv/
├── app/                     # 主应用（Kotlin + Media3 + Room + Glide + NanoHTTPD）
│   ├── core/catalog/        # 豆瓣片库、搜索相关性排序、离线/在线拼音联想、多仓聚合
│   ├── core/config/         # 多仓配置解码、网盘静/动态过滤、源去重
│   ├── core/player/         # M3U8 去广告代理、音频增强/DRC、帧率匹配、片头片尾跳过
│   ├── core/danmaku/        # 全网弹幕匹配与候选源管理
│   ├── core/health/         # 并发测速与健康评分
│   ├── core/spider/         # CatVod / QuickJS 调度与三方弹窗静默守卫
│   ├── core/storage/        # 原子存储与 WebDAV 云同步
│   ├── core/update/         # GitHub Releases 自动架构匹配与 OTA 升级
│   └── ui/                  # 首页、分类、详情、搜索、播放器、片单、设置、影人页
├── catvod/                  # 解耦的 CatVod 爬虫运行时与网络桥接模块
├── quickjs/                 # 轻量 QuickJS 引擎（arm32 & arm64）
└── docs/                    # 品牌视觉资产与实机截图
```

### 本地编译
环境要求：**JDK 17** 与 **Android SDK (`compileSdk 33`)**。

```bash
# 运行核心单元测试
./gradlew :app:testJava64DebugUnitTest

# 构建 32 位与 64 位 Release APK
./gradlew :app:assembleJava32Release :app:assembleJava64Release
```

产物输出在 `app/build/outputs/apk/java32/release/` 与 `app/build/outputs/apk/java64/release/`。

#### Release 签名配置（本地隔离，不入库）
如需正式签名，请在本地创建 `~/env/keys/glinttv.properties`（或通过环境变量 `GLINT_KEYSTORE_PATH`、`GLINT_KEYSTORE_PASS`、`GLINT_KEY_ALIAS`、`GLINT_KEY_PASS` 传入）：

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
