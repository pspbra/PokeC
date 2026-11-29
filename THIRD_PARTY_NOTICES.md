# 第三方组件与数据来源说明

PokeC 安卓版自身代码以 [MIT License](LICENSE) 发布。本文件列出编译/运行依赖的
第三方组件与外部数据来源，以及各自适用的许可。

> 本文件是合规说明，不重新分发任何第三方二进制。正式发行的 APK 会静态链接
> OpenCV，相关许可条款见下文。

## 构建与运行依赖

| 组件 | 版本 | 用途 | 许可 | 说明 |
|---|---|---|---|---|
| OpenCV | 4.12.0 | 图像处理 / 模板匹配 | Apache-2.0 | 以**静态库**形式链接进 `libpokec_core.so`；许可全文见 `third_party/opencv/LICENSE` |
| Android NDK / libc++ | NDK 29.0.14206865 | native 编译 | LLVM / Apache-2.0 与 BSD | 仅编译期使用 |
| AndroidX | — | **未使用** | — | 项目刻意不引入，仅用 Android Framework |
| Kotlin 标准库 | 随 Kotlin Gradle 插件 | 语言运行时 | Apache-2.0 | 由 AGP 打包 |

### OpenCV（Apache-2.0）

`libpokec_core.so` 静态链接了 OpenCV 的 `core` / `imgproc` / `imgcodecs` / `photo`
模块及其第三方依赖（libjpeg-turbo、libpng、libtiff、libwebp、libopenjp2、IlmImf、
tbb、protobuf 等），这些组件同样以 Apache-2.0 / BSD / MIT 等宽松许可发布。

- OpenCV 许可全文：<https://github.com/opencv/opencv/blob/4.12.0/LICENSE>
- 静态链接下需随分发保留 Apache-2.0 的许可与 NOTICE；本仓库的
  `third_party/opencv/LICENSE` 与 OpenCV 官方发行包中的 NOTICE 应随发行包一并提供。
- 获取方式：从 OpenCV 官方 Release 下载 `opencv-4.12.0-android-sdk.zip`，按 README「OpenCV SDK」放置。

## 数据来源

用户导入的数据包（`PokeC-data.zip`）与联网构建产出的 `data.json`、`Champions_Sprite/`
中的宝可梦资料与模板图片来源为：

| 来源 | 内容 | 说明 |
|---|---|---|
| [PokéChamp DB](https://pokemon-champ.com/) | 种族值、属性、特性、单/双打使用率 | 使用率统计与常见配置的原始数据 |
| [PokéAPI](https://pokeapi.co/) | 宝可梦基础资料、特性说明 | PokéChamp 缺项时的回退来源 |
| 52poke（神奇宝贝百科） | 图片直链、中文名 | 精灵图的原始出处 |

上述数据的权利归各自所有者；应用仅在本地抓取、缓存并用于识别与展示，
不将数据作为独立数据集重新分发。

## 宝可梦相关权利

宝可梦相关名称、形象与数据的权利归 Nintendo / Creatures Inc. / GAME FREAK inc.
及 The Pokémon Company 所有。本项目为**个人学习与技术研究用途的非官方工具**，
与上述公司无任何关联，也未获其授权或背书。

## 合规/风险提示

本应用通过 MediaProjection 截取屏幕并在悬浮窗中展示识别结果。是否被游戏或赛事
规则允许、是否存在账号风险，需使用者自行评估，本项目不提供任何保证。
