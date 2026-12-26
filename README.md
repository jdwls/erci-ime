# 二词输入法 · Erci IME

离线优先的 Android 中文输入法项目，同时包含 ErciLink 桌面端互联代码与本地词库构建工具。手机端应用 ID 为 `com.erci.ime`，当前版本 `0.1.0`。

> 本仓库是 2026-12-26 的 M27 工作快照。M27 把 Android 安装包拆成**真机 arm64-v8a**与**模拟器 x86_64**两份，每份只带当前设备所需的离线语音引擎；M26 已把随包中文词库换成白霜拼音核心词库；M25 已把全屏手写重做为“透明书写区 + 底部三行工具区”。分包、语音运行库解释与产物见 [M27 验收记录](docs/m27/01-M27真机模拟器分包验收记录.md)，词库迁移见 [M26 验收记录](docs/m26/01-M26白霜词库验收记录.md)，手写布局见 [M25 验收记录](docs/m25/01-M25验收记录.md)。

![全屏手写空闲状态：宿主页面透出，底部为三行键盘式工具区](docs/m25/screens/m25-idle.png)

![全屏手写：整屏落笔，候选在原工具条位置展开，右侧可清稿](docs/m25/screens/m25-ink.png)

## 功能概览

- **全屏手写**：直接使用 `InputMethodService` 自己的原生全屏窗口，不申请系统悬浮窗权限。上方是可透出宿主的整屏书写区，底部停靠工具条、标点/删除行与五键底排；候选在原工具条位置显示，支持逐笔撤回、仅清草稿的 `×`、标点、半屏切换和返回普通键盘。
- **多种输入方式**：26 键全拼、9 键、中英文候选、首屏 26 键叠写与独立半屏手写；具体布局与各里程碑实测见文档。
- **白霜拼音与联想**：M26 起随包中文词库由 [白霜拼音](https://github.com/gaboolic/rime-frost)（GPL-3.0）核心四表转换：615,840 条发音记录、613,854 个词，保留字词频与多音词读音；联想词由新词库重建，英文词库与用户选词记忆不变。`data-pipeline/` 保留固定上游摘要、下载/转换脚本和测试。
- **离线语音转写**：`:asr` 独立进程接入本地语音模型，语音浮层与键盘主进程隔离。较大的 SenseVoice 主模型（解压约228 MiB）按首次使用流程下载，不提交到 Git；APK 仅各带一套当前 ABI 的 ONNX Runtime / sherpa-onnx JNI 推理引擎（arm64 共约19.33 MiB，x86_64 共约21.26 MiB）和约1.72 MiB的 Silero VAD 分段模型，详见 [M27 语音运行库说明](docs/m27/01-M27真机模拟器分包验收记录.md#4-已经有语音大模型了为什么还要语音库)。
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
| `docs/` | 架构、需求、ADR、评审与逐里程碑验收记录；`docs/m26/` 是最新词库迁移交付说明，`docs/m25/` 是手写 UI 说明 |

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

仓库 **Releases** 页面附带 M27 的两份分包。它们使用相同 Android 调试签名，仅用于测试安装，不应当作商店正式签名包发布。

| 适用设备 | Release 下载资产 | 大小 | SHA-256 |
|---|---|---:|---|
| arm64-v8a 真机 | `app-mobile-device-debug.apk` | 36,176,527 B（34.50 MiB） | `E0253C0B84FD5D12E280E5ACA4F7D1C358DB4321688CA0E729447C7B07DE52C6` |
| x86_64 模拟器 | `app-mobile-emulator-debug.apk` | 38,199,281 B（36.43 MiB） | `3DAF48AC0FDA823A894DE655D9B077F8CDA4962AE1D5822620EBB40B40B0942F` |

M27 Release 标签为 `v0.1.0-m27-split-abi`，操作与边界见 [M27 分包验收记录](docs/m27/01-M27真机模拟器分包验收记录.md)。旧 M26 通用调试包 60,458,865 字节、`v0.1.0-m26-baishuang` 及更早的 M25 继续保留作历史，不再推荐日常安装。两份最终 APK 只放 Release 资产，不提交进 Git 历史；源码可重新构建。

## 仓库边界

`.gitignore` 排除 Gradle/IDE 缓存、`tools/` 本机调试材料、`local.properties`、`data-pipeline/raw*/` 原始语料与中间数据。`app-mobile/src/main/assets` 中随应用发布的词库与运行库会正常提交。`docs/m25/screens/` 与 `docs/m26/screens/` 归档最终验收所需的截图、UI dump 和测试输出，便于克隆后直接查看结果；`data-pipeline/frost-upstream.json` 记录白霜固定提交与摘要。

更多背景从 [总体架构与交付说明](docs/10-总体架构与交付说明.md) 及各专题文档开始阅读。

## 许可证

自 M26 起，随包中文词库为 [白霜拼音](https://github.com/gaboolic/rime-frost)（GPL-3.0）的派生数据；本项目随附测试安装包及源码按 **GPL-3.0** 分发，全文见 [LICENSE](LICENSE)。第三方归属、修改说明与无担保声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
