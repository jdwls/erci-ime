# 手机端接入 ErciLink 更新计划

状态：规划中，本轮不改业务代码。目标版本：下一个公开版本 **v0.1.43** 起分阶段交付，每次公开构建按既有规则同步递增 `versionName`/`versionCode`。

## 1. 现状与目标

- 桌面端已有协议内核 `core-protocol`、Windows 桌面端（设备配对、文字剪贴板同步、加密文件分块传输/续传）。桌面协议为 `v1`，TCP 47823，UDP 发现 48100，Ktor 传输实际使用 `ws://host:47823/v1/ws` 与 `http://host:47823/...`。
- `app-mobile` 当前只依赖 `core-engine`、`asr`，没有 `core-protocol`、没有 ErciLink Activity/Service/证书或传输适配器，所以不能与桌面端互联。
- 目标：让 **二词输入法 Android 安装包内的 ErciLink 页面/服务** 能与现有 Windows 桌面端真正扫码或输入互联码配对，在双方同意时同步剪贴板文字、收发文件，并且不影响输入法首帧、词库/语音内存和隐私边界。

## 2. 必须先过的技术门（Spike，1个短迭代）

### Gate A：协议代码能否在 Android 运行
- 新增独立 Android library 模块 `:link-android`（包名 `com.erci.link.android`），依赖 `:core-protocol`；先写最小编译+设备运行探针，验证 `kotlinx-serialization-json 1.7.3`、coroutines 1.9.0、BouncyCastle `bcprov-jdk18on 1.79` 在 minSdk26/targetSdk35、R8 可用。不要为了适配而另写一套协议/算法。
- 若 BouncyCastle jdk18on 在 Android 出现 JDK API 缺失，优先仅替换为通过同版本向量测试的 Android 兼容 BC 产物；不得降低密钥交换/AES-GCM 参数。
- 保持 `core-protocol` 纯 JVM、现有桌面测试全绿；协议缺陷只做兼容修复并三端回归。

### Gate B：局域网明文传输策略
- 手机现有 `usesCleartextTraffic=false`，`network_security_config.xml` 只放行 localhost/127.0.0.1/10.0.2.2；Ktor 桌面端是 `ws://`/`http://`，所以 Android 当前会被网络安全策略拦住。协议已有应用层加密，但传输仍是明文 HTTP/WS。
- 需要产品/安全负责人明确选路：
  1. 推荐首版：只对 ErciLink 的私有局域网地址放行明文传输，AI 客户端仍由代码强制 HTTPS；Android manifest 的网络安全策略是应用级，不能按 CIDR 精细放行，因此要做启动前地址白名单（RFC1918/link-local/已发现局域网）+禁止公网远端+不全局降低 AI 校验，并在安全文档说明取舍。
  2. 更安全但更大改造：桌面/手机都改 TLS 或自定义加密传输，保协议升级与兼容；不作为首版阻塞地雷。
- 没有明确同意不以“debug 能用”偷偷放进正式包。

### Gate C：后台运行模型
- Android 14/15 前台服务类型/超时、Android 10+ 后台剪贴板限制必须正视。推荐首版采用**按需会话**：用户在 ErciLink 页手动开启互联/传输时启动短时前台服务（`dataSync` 类型，独立 `:link` 进程），持续通知显示状态，停止/退出立即断开；不承诺开机常驻或后台永久剪贴板监听。
- 文件传输期间使用前台服务+通知进度；Android 15 `dataSync` 有时长上限，超限/被用户停止必须安全断开并提示，不绕过电池优化。
- 独立 `:link` 进程避免协议/传输对象与主输入法进程的词库、语音JNI争堆，防再次出现模拟器词库OOM；进程死亡不影响键盘打字。
- 剪贴板首版采用**显式同意**：本机在 ErciLink 页面/快捷键点“发送剪贴板”或仅应用在前台且用户启用同步；安全输入框/密码、剪贴板敏感标记 `EXTRA_IS_SENSITIVE` 永不读取/发送。远端内容先进入互联历史并明确提示，写回系统剪贴板失败时退回“点选复制/插入”，不自动粘贴进用户输入框。

## 3. 模块与接口边界

### 新增 `:link-android`（Android 平台适配层，不依赖 Compose）
- `AndroidTransportFactory`：Ktor Client/CIO 或经 Gate A 验证的 Android 客户端，实现 `TransportFactory.listen/connect/blob`，与原桌面 `KtorTransportFactory` 同帧/同 HTTP blob 语义。
- `AndroidKeyProtector` + `AndroidIdentityStore`：用 Android Keystore 保护设备身份私钥；文件放应用私有 noBackupFiles，权限 600，密钥不可导出，日志只用 `Log.redact` 同类脱敏，不输出密钥/配对码/明文。
- `AndroidTrustStore`：已配对公钥/设备名，撤销即删除信任并断开会话；沿用桌面 v1 指纹/证书钉扎约束，不跳过服务端校验。
- `AndroidClipboardBridge`：仅显式/前台读取文本；`ClipGuard` 防回环；观测 Android `ClipDescription` 的敏感标记。
- `AndroidFileSink`：SAF 输入流/输出流写 `.part` 后原子替换到用户选择的下载目录；API29+可存 MediaStore.Downloads，低版本仅应用可控目录，不申请 MANAGE_EXTERNAL_STORAGE。
- `LinkDiscovery`：NsdManager 发现 `_erci-link._tcp` + UDP广播/单播（MulticastLock），发现失败仍允许手动主机/IP。权限仅 `INTERNET`、`ACCESS_NETWORK_STATE`、`CHANGE_WIFI_MULTICAST_STATE`，按需处理运行时通知/相机权限，不采联系人/位置等超范围权限。

### App 侧
- `app-mobile` 依赖 `:link-android`；新 Activity `ui.link.LinkHomeActivity`（经典 View，与其他二级页一致主题），四个分区/分页：设备、剪贴板、文件、互联设置。
- 设置主页“互联与同步”分组新增“跨设备互联 ErciLink”入口；只有用户主动进入并开启才启动服务，不在输入法首帧初始化网络/词库。
- 新 `ErciLinkService : Service`（`:link` 进程）持有协议栈，App 只通过 AIDL/受控 Binder 调 start/pair/list/send/pick 等；状态走 `StateFlow`/回调，Activity 销毁不停用户明确开启的任务。
- 版本：桌面端与手机端同一发布节奏时同步 `APP_VERSION` 与 Android `versionName`；协议版本独立 `Protocol.VERSION`，应用升级不得偷偷改协议v1。

## 4. 分阶段实施与验收

### P0 安全传输与适配器骨架（先不发布）
- 完成 Gate A/B/C 决策记录；`link-android` 可编译、KeyProtector/Identity/TrustStore 单测；Android 真机/模拟器与桌面 `LinkLoopbackTest` 同协议握手能建立加密会话。
- 验收：无桌面代码重写；密钥不落明文；手机私有局域网策略明确；独立进程杀死后键盘仍可用。

### P1 配对与设备管理（v0.1.43 首个可用版）
- 桌面生成6位互联码，手机输入 → 双向数字一致确认 → 信任保存 → 上线/断开/取消配对。
- 手机展示自己的6位码给桌面端“连接另一台设备”使用，确认双方向都可用。
- QR 第二小步：复用 `core-protocol` 配对载荷生成/解析，增加相机扫码页面（CAMERA按需权限）；相机不可用/拒绝时6位码始终可完成配对。
- 验收：真实 Windows+Android 同一 Wi-Fi 配对、重启后已配对设备重连；错码/过期/重复/拒绝、网络切换/断开全部明确状态；日志无互联码/私钥。

### P2 剪贴板文字同步
- 显式发送/前台同步、ClipGuard防回环、远端历史、写回剪贴板失败的可恢复操作。
- 安全输入法和敏感剪贴板一律跳过；不写明文历史，历史关闭/清空立即生效。
- 验收：双向各10次随机中文/emoji/长文本无误、无回环；密码框复制/敏感标记不发送；断网重连不重复写入；UI/日志/历史无明文泄露证据。

### P3 文件互传与续传
- SAF 选文件发送；接收前确认文件名/大小/总大小；1MB 加密块；进度/取消/失败原因；中断续传；SHA-256核对；重名文件自动编号不覆盖。
- 验收：手机→桌面、桌面→手机双向小文件/多文件/大于100MB；中途杀进程/切网后续传，最终摘要一致；空间不足/源文件变化/取消清理 `.part`；Android各代存储路径通过。

### P4 UI打磨、后台与包体
- 按 M38/M39 主题风格统一四页；通知渠道、前台状态、停止/暂停；大字体/320dp窄屏/横屏不溢出；错误可读且不暴露内容。
- 检查 APK 增量/内存/启动耗时：目标不增加输入法主进程常驻开销、不拖慢键盘首帧/候选，协议只在 `:link` 进程加载；可选功能若包体增加明显，评估单独 companion APK 或按feature交付但需用户确认，不静默膨胀。
- 开源头像/权限/隐私说明更新。

### P5 真机矩阵与发布
- Windows 桌面 + 至少一台真实 arm64 手机同 Wi-Fi；另测两 Android? 若协议 client/server 两端都实现再测互传；模拟器仅回归不能代替真机。
- 飞行模式/断网/切Wi-Fi/睡眠/后台限制/通知拒绝/存储拒绝/相机拒绝/过期码/并发传输；抓包确认业务明文未泄漏（应用层密文）。
- 版本更新：例如从 v0.1.42 → v0.1.43，`versionCode` 同步递增；核对 badging、APK摘要、真机/模拟器包、README/升级说明。桌面改动时同步桌面 `APP_VERSION`。
- 发布门槛：P1–P3必须过，未验证能力明示实验/未测；不得以“桌面回环绿”替代手机真机证据。

## 5. 主要风险与回退
- BC/Android、明文策略未批准：停在P0，不把不安全工作模式推正式版。
- 部分 OEM 杀后台/禁 mDNS：用户可见说明，允手动IP与前台保持；不申请自启动/忽略电池优化。
- 剪贴板后台限制：首版显式同步/前台同步，不宣称全自动后台常驻。
- 文件权限/大文件：仅SAF，低存储/取消清理，保留 `.part`供续传。
- 与输入法争内存：协议独立进程和按需启动；若增量不可接受，回退成单独 ErciLink companion APK，输入法默认不加载。

## 6. 推荐立即执行顺序
1. 先做 Gate A 编译/运行探针与 Gate B 安全策略拍板（没有这两项，UI写出来也连不上或不能上线）。
2. P1 六位码配对先打通，再做剪贴板，最后文件传输；QR相机排在6位码之后。
3. 每阶段在模拟器跑单测、对应真机一次Windows联调；每次对外交付才递增版本，不沿用旧版本号。
