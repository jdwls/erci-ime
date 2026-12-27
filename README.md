# 二词输入法 · Erci IME

离线优先的 Android 中文输入法项目，同时包含 ErciLink 桌面端互联代码与本地词库构建工具。手机端应用 ID 为 `com.erci.ime`，桌面端版本 `0.1.43`。当前版本 `v0.1.43`（Android `versionName=0.1.43`、`versionCode=1043`）。每次发布必须同步更新本版本号、`app-mobile/build.gradle.kts` 与设置页后备版本，并在发布前核对 APK badging；不得只递增 M 里程碑而沿用旧版本号。

> 本仓库是 2026-12-27 的 **M40** 工作快照，当前推荐 Release 为 `v0.1.0-m40-toolbar-drag`。M40 修复工具编辑拖动：原图标随手指 continuous translationX 跟手，松手才重排保存，取消不改序，并关闭裁切避免重叠。包含 M39 两排横滑候选、联想×、删除后联想回退、换行清联想、联想词频、128精确候选、字母滑选、删除上滑清空、记忆双页及全部历史整改。M28 将离线语音改为 **FunASR Paraformer-zh** 并装入自编译最小 ONNX Runtime，仍分 **arm64-v8a 真机**与 **x86_64 模拟器**两包；M30–M33 继续交付全拼首字母简拼（zmy→怎么样）、用过的字词跨别名置顶、手写识别成功自动清可见墨迹、26键手写提高触发门槛、错误拼音分层纠错、长按删除键连续删除，以及完整拼音精确整词优先（ru→如、入…先于如果、如何）。语音模拟器解码有实测，arm64真机仍无实体机验收；各轮边界见 `docs/m28/`、`docs/m30/`–`docs/m33/`。

![全屏手写空闲状态：宿主页面透出，底部为三行键盘式工具区](docs/m25/screens/m25-idle.png)

![全屏手写：整屏落笔，候选在原工具条位置展开，右侧可清稿](docs/m25/screens/m25-ink.png)

## 功能概览

- **全屏手写**：直接使用 `InputMethodService` 自己的原生全屏窗口，不申请系统悬浮窗权限。上方是可透出宿主的整屏书写区，底部停靠工具条、标点/删除行与五键底排；候选在原工具条位置显示，支持逐笔撤回、仅清草稿的 `×`、标点、半屏切换和返回普通键盘。
- **多种输入方式**：26 键全拼、9 键、中英文候选、首屏 26 键叠写与独立半屏手写；具体布局与各里程碑实测见文档。
- **白霜拼音与联想**：M26 起随包中文词库由 [白霜拼音](https://github.com/gaboolic/rime-frost)（GPL-3.0）核心四表转换：615,840 条发音记录、613,854 个词，保留字词频与多音词读音；联想词由新词库重建，英文词库与用户选词记忆不变。`data-pipeline/` 保留固定上游摘要、下载/转换脚本和测试。
- **离线语音转写**：`:asr` 独立进程使用 FunASR Paraformer-large 中文 int8 量化模型（ORT封装约227.58 MiB，首次语音时下载227 MB归档并校验解压），用自编译的 ONNX Runtime 1.17.1 最小运行时与既有 sherpa-onnx JNI 推理；VAD 为随包的 ORT 格式 Silero。APK 不再含原完整15–17 MiB运行时，arm64/x86_64 两包分别约23.07/23.38 MiB。中文普通话词错误率公开指标优于原 SenseVoice，代价是英文/多语能力减弱、当前输出汉字数字且标点不完整；不是录音上传云端模型。
- **本地记忆与编辑工具**：常用号码、账号等本地记忆管理，候选栏工具编辑与主题、键盘尺寸设置。
- **ErciLink 互联**：`app-desktop/` 与 `core-protocol/` 提供同局域网设备配对、剪贴板同步与文件传输的桌面端及协议实现；不属于输入法主 APK。

> 竞品名称仅用于说明交互参考；本项目不包含或复制小米、讯飞等厂商的专有素材。第三方依赖和语料许可见各模块说明及历史评审文档。

## 目录

| 路径 | 说明 |
| --- | --- |
| `app-mobile/` | Android 输入法（Kotlin、Gradle，minSdk 26 / targetSdk & compileSdk 35） |
| `asr/` | 离线语音转写模块与 Android native 运行库 |
| `core-engine/` | 候选召回、词库格式、拼音/英文算法等纯 JVM 模块 |
| `core-protocol/` | ErciLink 桌面互联协议与加密原语 |
| `app-desktop/` | ErciLink 桌面端 |
| `data-pipeline/` | 白霜拼音 → ERCI 转换、英文词库和联想词构建工具；入口见其 README |
| `licenses/` | GPL-3.0 全文；随包派生词库的来源与许可见 `THIRD_PARTY_NOTICES.md` |
| `assets/` | 二词输入法品牌图标与桌面图标源文件 |
| `docs/` | 架构、需求、ADR、评审与逐里程碑验收记录；`docs/m28/` 是 FunASR模型与最小运行时交付说明，`docs/m30/`–`docs/m33/` 是候选排序、手写/删除与个人词整改，`docs/m26/` 是词库迁移说明 |

## 构建 Android 安装包

环境：Windows / macOS / Linux，JDK 17、Android SDK（Platform 35、Build Tools）。Gradle Wrapper 8.11.1 由仓库自带；如果默认下载镜像不可达，可修改 `gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl`。

```powershell
# 仅在 SDK 不在默认位置时需要；本机路径不要提交到仓库
Set-Content local.properties "sdk.dir=<你的 Android SDK 绝对路径，注意转义反斜杠>"

# 真机（arm64-v8a）
.\gradlew.bat :app-mobile:assembleDeviceDebug
# 模拟器（x86_64）
.\gradlew.bat :app-mobile:assembleEmulatorDebug

# macOS / Linux 将 .\gradlew.bat 换成 ./gradlew，任务名相同
# 也可一次构建两份：.\gradlew.bat :app-mobile:assembleDeviceDebug :app-mobile:assembleEmulatorDebug
```

| 设备 | 产物 | 随包语音 native 库 |
|---|---|---|
| arm64 真机 | `app-mobile/build/outputs/apk/device/debug/app-mobile-device-debug.apk` | 仅 `arm64-v8a` |
| x86_64 模拟器 | `app-mobile/build/outputs/apk/emulator/debug/app-mobile-emulator-debug.apk` | 仅 `x86_64` |

首次启用需在系统“语言与输入法”中选择 **二词输入法**（这只是选择输入法，不需要悬浮窗授权）。两份包使用相同包名与调试签名，按设备选装对应版本，不要同时装两份。旧通用包构建测试属于 M26 及以前，M27 不再生成通用 APK。

验证命令：

```powershell
.\gradlew.bat :app-mobile:lintDeviceDebug :app-mobile:lintEmulatorDebug
```

M27 两种变体均构建成功、lint 为 0 errors / 68 warnings（多出的是单 ABI 包对 ChromeOS 的预期 `ChromeOsAbiSupport` 提示）。模拟器包已升级安装启动并显示键盘；真机包已核对 manifest 与实际 ZIP 只有 `arm64-v8a`，当前无实体 arm64 设备，未冒称真机运行验收。词库边界与冷启耗时见 [M26 验收记录](docs/m26/01-M26白霜词库验收记录.md)，M25 UI 证据见 [M25 验收记录](docs/m25/01-M25验收记录.md)，分包核对见 [M27 验收记录](docs/m27/01-M27真机模拟器分包验收记录.md)。

## 下载调试包

**当前唯一推荐正式发布：`v0.1.43`**，Android `versionName=0.1.43`、`versionCode=1043`，桌面 `APP_VERSION=0.1.43`。含 M28–M43 全部输入法整改，以及 M45 账号＋密码自动发现/双向认证配对（不做六位码、不扫码、不申请相机）；账号通道目前只完成配对在线状态，不含剪贴板/文件内容。不要再从旧发布页下载。两份 APK 均为调试签名，不应当作商店正式签名包。

| 适用设备 | v0.1.43 下载资产 | 大小 | SHA-256 |
|---|---|---:|---|
| arm64-v8a 真机 | `app-mobile-device-debug.apk` | 24,490,041 B（23.36 MiB） | `45AF34806B553EFBE477FCB92E8658684F192FB9FE79FE73087CE2FA82AC03DD` |
| x86_64 模拟器 | `app-mobile-emulator-debug.apk` | 24,808,859 B（23.66 MiB） | `030AC292DEA72BB1889C8C55697BC42E18CCAFE79CF0BE424EA548A06F20F071` |

首次语音使用的模型归档继续放在历史预发布资产 `v0.1.0-m28-funasr-slim/paraformer-zh-int8-ort-m28.tar.bz2`（226,801,876 B，SHA-256 `84EBF76844FBA589B6A399D76BA154B386BB62F1EF59FCFE0D7B588ADE39AEDB`），应用内下载URL未改。M27/M26历史包仅用于回归追溯。M33 全量规则：完整拼音精确命中的词优先于更长前缀词（实际词库 `ru → 如、入、汝、乳、儒…`），其上是用户用过的字词按个人次数置顶；无精确前缀时才进入简拼、声母兜底或纠错。

## 仓库边界

`.gitignore` 排除 Gradle/IDE 缓存、`tools/` 本机调试材料、`local.properties`、`data-pipeline/raw*/` 原始语料与中间数据。`app-mobile/src/main/assets` 中随应用发布的词库与运行库会正常提交。`docs/m25/screens/` 与 `docs/m26/screens/` 归档最终验收所需的截图、UI dump 和测试输出，便于克隆后直接查看结果；`data-pipeline/frost-upstream.json` 记录白霜固定提交与摘要。

更多背景从 [总体架构与交付说明](docs/10-总体架构与交付说明.md) 及各专题文档开始阅读。

## 许可证

自 M26 起，随包中文词库为 [白霜拼音](https://github.com/gaboolic/rime-frost)（GPL-3.0）的派生数据；本项目随附测试安装包及源码按 **GPL-3.0** 分发，全文见 [LICENSE](LICENSE)。第三方归属、修改说明与无担保声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
