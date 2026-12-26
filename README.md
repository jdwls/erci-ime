# 二词输入法 · Erci IME

离线优先的 Android 中文输入法项目，同时包含 ErciLink 桌面端互联代码与本地词库构建工具。手机端应用 ID 为 `com.erci.ime`，当前版本 `0.1.0`。

> 本仓库是 2026-12-26 的 M25 工作快照。最新改动是把全屏手写重做为参考小米输入法交互的“透明书写区 + 底部三行工具区”；各能力已经验证的范围与剩余边界以 [M25 验收记录](docs/m25/01-M25验收记录.md) 和更早里程碑文档为准。

![全屏手写空闲状态：宿主页面透出，底部为三行键盘式工具区](docs/m25/screens/m25-idle.png)

![全屏手写：整屏落笔，候选在原工具条位置展开，右侧可清稿](docs/m25/screens/m25-ink.png)

## 功能概览

- **全屏手写**：直接使用 `InputMethodService` 自己的原生全屏窗口，不申请系统悬浮窗权限。上方是可透出宿主的整屏书写区，底部停靠工具条、标点/删除行与五键底排；候选在原工具条位置显示，支持逐笔撤回、仅清草稿的 `×`、标点、半屏切换和返回普通键盘。
- **多种输入方式**：26 键全拼、9 键、中英文候选、首屏 26 键叠写与独立半屏手写；具体布局与各里程碑实测见文档。
- **本地词库与联想**：随包中文词库、英文词库、联想词与用户选词记忆；`data-pipeline/` 保留可复现的本地构建脚本。
- **离线语音转写**：`:asr` 独立进程接入本地语音模型，语音浮层与键盘主进程隔离；较大的主模型按首次使用流程获取，不提交到 Git。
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
| `data-pipeline/` | 词典、联想词、手写字表等本地构建工具 |
| `assets/` | 二词输入法品牌图标与桌面图标源文件 |
| `docs/` | 架构、需求、ADR、评审与逐里程碑验收记录；`docs/m25/` 是最新交付说明 |

## 构建 Android 安装包

环境：Windows / macOS / Linux，JDK 17、Android SDK（Platform 35、Build Tools）。Gradle Wrapper 8.11.1 由仓库自带；如果默认下载镜像不可达，可修改 `gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl`。

```powershell
# 仅在 SDK 不在默认位置时需要；本机路径不要提交到仓库
Set-Content local.properties "sdk.dir=<你的 Android SDK 绝对路径，注意转义反斜杠>"

# Windows
.\gradlew.bat :app-mobile:assembleDebug
# macOS / Linux
./gradlew :app-mobile:assembleDebug
```

产物位于 `app-mobile/build/outputs/apk/debug/app-mobile-debug.apk`。首次启用需在系统“语言与输入法”中选择 **二词输入法**（这只是选择输入法，不需要悬浮窗授权）。

验证命令：

```powershell
.\gradlew.bat :app-mobile:lintDebug :app-mobile:testDebugUnitTest
```

M25 最终构建的 `assembleDebug` 与 `lintDebug` 均成功（0 errors / 67 warnings）；`app-mobile` 的 JVM 测试任务为 `NO-SOURCE`，因此功能验收以模拟器实拍和读取宿主实际文本为准。证据与未实测项见 [M25 验收记录](docs/m25/01-M25验收记录.md)。

## 下载调试包

仓库 **Releases** 页面随本次上传附带 `app-mobile-debug.apk`。该 APK 使用 Android 调试签名，仅用于测试安装，不应当作商店正式签名包发布。

- M25 测试包：58,834,011 字节，SHA-256 `07FE496CB2B9C803FD8349026FA4C98A885AE24180CECAD612C5FF1161B90CD5`。
- 本机最终产物只放在 Release 资产，不提交进 Git 历史；源码可重新构建同版本。

## 仓库边界

`.gitignore` 排除 Gradle/IDE 缓存、`tools/` 本机调试材料、`local.properties`、`data-pipeline/raw*/` 原始语料与中间数据。`app-mobile/src/main/assets` 中随应用发布的词库与运行库会正常提交。`docs/m25/screens/` 只归档 M25 最终验收所需的截图、UI dump 和测试输出，便于克隆后直接查看结果。

更多背景从 [总体架构与交付说明](docs/10-总体架构与交付说明.md) 及各专题文档开始阅读。
