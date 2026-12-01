# PokeC 安卓版 — Champions 队伍识别（悬浮窗）

安卓悬浮窗工具：悬浮在《宝可梦冠军》画面上，截取「请选出 N 只」的队伍选择界面，
离线识别对方与我方各 6 只宝可梦，展开成半透明面板显示中文名、属性、六维、
特性说明与常见配置（按单打/双打使用率）。

识别核心是用 NDK 编译成 `libpokec_core.so` 的 C++ 模板匹配，**不联网上传任何
截图或对局数据**，所有识别都在本机完成。

## 功能

- **悬浮窗**：可拖动气泡，点击展开横屏 3×2 的队伍面板；竖屏时内容自动旋转 90°。
- **两种识别入口**：
  - 实时识别：打开悬浮窗后授权录屏，周期检测选人界面，出现后自动识别；
  - 手动选图：从相册/文件里选一张截图，走同一条识别管线。
- **双方队伍**：面板里可切换「我方 / 对方」。
- **卡片内容**：主图、中文名（含形态标注）、属性、六维、相克关系；
  点击名字看常见招式/道具/性格，点击特性看说明，Mega 形态可切换。
- **模式判别**：单打（选 3 只）/ 双打（选 4 只）由模板自动判定；
  分数不足时只报「画面已出现」，不判模式。
- **形态归一**：Mega / 地区形态等有独立资料才单列，否则归一到本体。
- **三种取数方式**：从 GitHub Release 直接下载数据包（推荐、自动校验导入）、用「打开数据包」导入本地 zip，或用「构建数据」联网抓取（慢，首次可能数十分钟到数小时）。
- **数据更新**：联网构建是增量式的——已存在的精灵图跳过、失败条目保留旧数据。
- **版本查看与更新**：主界面显示当前版本号，支持检查 GitHub Release 新版本并应用内下载安装。
- **免 Google 服务**：纯 Framework，无 AndroidX / Google Play 依赖。

## 目录结构

```text
├── app/src/main/
│   ├── assets/templates/          8 张识别模板（约 170 KB，随 APK 发布）
│   ├── cpp/                       识别核心（C++20，CMake + NDK）
│   │   ├── jni_bridge.cpp         JNI 入口
│   │   ├── qt_compat.h            最小 Qt 兼容层（仅识别核心使用）
│   │   ├── data/battle_mode.h
│   │   └── vision/                sprite_db / vision_engine / image_io
│   ├── java/com/pokec/overlay/    Kotlin 平台层
│   │   ├── CaptureOverlayService  前台服务、录屏、自动检测
│   │   ├── OverlayBubble/Panel    悬浮气泡与队伍面板
│   │   ├── data/                  数据导入与查询
│   │   ├── ui/                    卡片、面板、对话框
│   │   ├── updater/               联网构建数据、GitHub Release 数据下载与应用自更新
│   │   └── vision/                JNI 封装
│   └── res/                       布局、样式、图标
├── third_party/opencv/            OpenCV 的 LICENSE；SDK 本体**不入库**（见下文「OpenCV SDK」）
├── dist/                         编译产物与 PokeC-data.zip（**不入库**，见下文「数据从哪来」）
└── 安卓单打/双打实机测试截图.jpg    2688×1216 识别基准图
```

## OpenCV SDK

识别核心依赖 OpenCV 4.12.0 的安卓静态库，仓库不带这份二进制，首次构建前手动下载：

1. 下载 <https://github.com/opencv/opencv/releases/download/4.12.0/opencv-4.12.0-android-sdk.zip>
   （约 300 MB）。
2. 解压，把里面的 `OpenCV-android-sdk/sdk/native/` 整个复制到
   `third_party/opencv/sdk/native/`。
3. 只需要 arm64 真机：`native/` 下 `staticlibs/`、`3rdparty/libs/`、`libs/` 里的其它 ABI
   目录可以删掉（约 800 MB），`jni/` 必须完整保留。

## 数据从哪来

**APK 不内置识别数据**，只带 8 张识别模板。`data.json` 与精灵图库需要用户自己提供，
首次启动的向导里有三个按钮：

| 方式 | 做法 | 耗时 |
|---|---|---|
| **从 GitHub 下载数据包**（推荐） | 应用内直接拉取 GitHub Release 中的 `PokeC-data*.zip` 并校验导入 | 几秒～十几秒 |
| **打开数据包** | 手动取得 `PokeC-data.zip` 并传进手机，点按钮选中它 | 几秒 |
| **构建数据** | 联网从 52poke / PokéChamp / PokéAPI 抓取全部素材 | 数十分钟到数小时 |

导入时先在缓存里解压并校验（`data.json` 能否解析、精灵图目录是否为空），
通过后才整体替换现有数据；失败会保留原数据。

数据包随 GitHub Release 发布（文件名形如 `PokeC-data-<date>.zip`）。
结构如下，`data.json` 与 `Champions_Sprite/` 必须位于 zip 根目录，模板可选：

```text
PokeC-data.zip
├── data.json
├── Champions_Sprite/<ID>/Champions_<ID>[_s]_Sprite.png
└── Trigger*.png / Mode*.jpg ...     # 可选，缺省由 APK 内嵌模板补齐
```

## 构建

**前置条件**

| 依赖 | 版本 | 说明 |
|---|---|---|
| JDK | 17+（已在 21 上验证） | AGP 9.x 要求 |
| Android SDK | compileSdk 36 / targetSdk 36 / minSdk 29 | 需已安装对应 platform |
| Android NDK | 29.0.14206865 | 由 `app/build.gradle.kts` 指定 |
| SDK CMake | 3.22.1 | `sdkmanager "cmake;3.22.1"` |

**步骤**

```powershell
# 1) 按「OpenCV SDK」一节下载并放置 third_party/opencv/sdk/native/（只需一次）

# 2) 建 local.properties 指向本机 Android SDK（Android Studio 打开项目时会自动生成）
#    sdk.dir=C:/Android/Sdk        <- 换成你机器上的路径（正斜杠，避免转义）

# 3) 构建
./gradlew.bat :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`，约 13 MB，体积几乎全是 OpenCV
静态链接的 native 库。只支持 `arm64-v8a`（真机），不提供模拟器 ABI。

> 构建路径含中文时，`gradle.properties` 里的 `android.overridePathCheck=true`
> 已放行 Gradle；若 CMake/Ninja 在中文路径下报错，把整个项目复制到纯 ASCII
> 路径（如 `C:\dev\PokeC`）再构建。



## 安装与使用


需要三项权限：悬浮窗、通知（Android 13+）、录屏（每次打开悬浮窗都要确认）。

1. 首次启动进入向导：导入数据包（或联网构建）→ 授予权限 → 进入主界面。
2. 识别核心在后台预热，约 30–60 秒；预热完成前不能识别。
3. 主界面：「打开悬浮窗」开始实时识别，或「打开截图并识别」手动选一张图。
4. 没有数据时，这两个按钮会提示先导入数据。

**悬浮窗操作**

| 操作 | 效果 |
|---|---|
| 拖动气泡 | 移动位置 |
| 点击气泡 | 展开 / 收起面板（只显示最近一次结果，不触发识别） |
| 长按气泡 | 停止悬浮窗 |
| 面板右上「我方 / 对方」 | 切换队伍 |
| 面板右上「×」 | 关闭面板 |

游戏进入选人界面后自动识别；识别期间面板若开着会暂停自动检测，避免面板挡住画面。

## 发布

清单：

| 附件 | 说明 |
|---|---|
| `PokeC-<version>.apk` | 签名后的正式 Release 安装包（不含识别数据，供安装及应用内自更新） |
| `PokeC-data-<date>.zip` | 按「修改识别数据」打包的数据包，供应用内「从 GitHub 下载数据包」或「打开数据包」导入 |
| `third_party/opencv/LICENSE` | Apache-2.0 静态链接的合规要求 |

> 数据包和 APK 分开挂，只更新资料时用户不用重装应用；应用内「从 GitHub 下载数据包」会自动查找最新包含数据的 Release。

## 许可与免责

- 本项目代码：MIT，见 [LICENSE](LICENSE)。
- 第三方组件与数据来源：见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 宝可梦相关权利归 Nintendo / Creatures Inc. / GAME FREAK inc. 及
  The Pokémon Company。本项目为个人学习与技术研究用途的非官方工具，未获授权或背书；
  截屏/悬浮窗是否被游戏或赛事规则允许、是否存在账号风险，需使用者自行评估。

## 相关项目

- **PokeC Windows 版**（独立仓库）：同一套识别核心的桌面实现，支持 MuMu / WGC / OBS
  截图后端。
