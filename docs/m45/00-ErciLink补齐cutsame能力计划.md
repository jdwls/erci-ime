# ErciLink 补齐 cutsame 能力实施计划（M45起）

基准：参考 cutsame 的体验与边界，但保留 ErciLink 自己的账号派生密钥+双向HMAC+AES-GCM协议，不混用 cutsame TLS协议。

## 现状基线
- 已真实验收：账号配对、Rust→Android与Android→Rust加密文字、双向加密文件（1.39MiB/2.22MiB SHA-256一致）。
- 已验证单测：AES-GCM双向剪贴板、空闲连接保持、多块文件、重名、从对齐.erci-part续传。
- 已写待端到端：v0.1.52自动剪贴板监听/回写/回声抑制；v0.1.51加密历史与复制回放。
- 未实现：进度条与取消、分享面板、Windows右键、多流多设备、最终安装器/Release同步。

## P1 文字/历史稳定性（先验收再发布）
1. 人工/脚本真实测试：默认IME二词输入法、前台:link服务在线、另一应用复制 → Rust收到 → Rust发送 → Android系统剪贴板自动更新且不回传。
2. 增加自动同步开关与仅安全标记过滤说明；测试敏感标记跳过、64KiB拒绝、断开自动注销监听。
3. 加密历史实测：收发记录出现、服务停止重启同账号可解密、不同账号/错密码不可解密、复制回放成功、清空入口。
4. 修冷启动偶发首次auth_failed：已绑定监听后短暂延迟自动重试，UI明确启动中。

## P2 传输进度与取消（本轮开始）
1. Android账号页将FileProgress转为百分比/已传字节，显示进度条、文件名、状态；完成/失败隐藏或显示结果。
2. AccountLinkNode发送循环每个分块检查取消请求；取消后不再发送剩余块，保留接收端.erci-part供下次续传。
3. 服务Binder提供 transferState/cancelFileSend；页面在传输中显示取消按钮。
4. 验收：多块传输中途取消，接收端无完整文件、保留对齐临时文件；重发完成SHA-256一致；取消后新发送可正常开始。

## P3 分享与系统入口
1. Android `ACTION_SEND`文本：应用内分享入口读取extra文本，优先走现有账号通道；文件URI通过ContentResolver复制到cache再sendFile；需要服务已登录在线，未开启时明确提示。
2. Android动态分享目标（已连接设备每台一个目标）：先从文本/文件分享Intent托盘开始，再实现ShortcutInfo动态目标；设备增减更新，取消/退出清理。
3. Windows Rust资源管理器右键：用户级HKCU注册（不需管理员），发送到ErciLink子菜单，选择文件入GUI待发送队列，退出/卸载清理；不静默后台发送。
4. 验收：系统相册分享照片、浏览器分享链接、文件管理器多选；桌面右键文本/多文件并核对SHA-256。

## P4 多流多设备与性能
1. 同账号全部在线设备可选/全发，按对端独立传输状态，避免单连接阻塞。
2. Rust发送端允许多个并发流与分段调度，Android先2流后按低内存设备降级；每流独立transfer_id索引，接收端按offset集合/连续确认，不改变v1分块语义。
3. 基准测100MB附近吞吐、内存、取消/失败恢复；避免4GiB边界一次读入内存。

## P5 真机矩阵与交付
1. 真实Windows+arm64 Android同Wi-Fi自动发现、配对、双向文字/文件、断线续传；模拟器 adb forward仅回归不能代替真机。
2. 权限/网络切换/OEM后台限制/敏感剪贴板；异常存储满、源文件改变、重复名称。
3. 版本每次发布递增Android versionName/versionCode、Rust版本；构建arm64/x86_64/Windows zip，更新README和GitHub Latest；推送失败重试明确未发布状态。
4. Rust旧v1互通、托盘实际点击、安装器/升级列独立收尾，不与P1–P3混称完成。

## 实施进度（2026-12-27）
- P2 部分：Android v0.1.53 已加入真实进度条与协作取消；核心节点与双包构建/lint/测试通过，UI中途取消→续传尚待设备验收。
- P3 部分：Android v0.1.54 已加入系统分享面板单条文字/单文件入口（发送确认、安全原名、缓存清理）；核心测试与模拟器/arm64 双包构建/lint通过，未做真实相册/浏览器分享验收，未实现动态设备目标和多文件分享。
- P3 Windows：Rust v0.1.51 已实现可选 HKCU 右键普通文件入口、单实例控制通道转发和 GUI 待发送队列；真实注册→读取默认名/图标/命令→移除清理与 Rust 测试通过。未做真实资源管理器点击/无主实例GUI启动人工验收；不自动注册、不静默发送，只支持普通文件。
- P3 Android v0.1.55：系统分享新增 ACTION_SEND_MULTIPLE（*/*），ClipData文件URI回退、最多32个文件、确认后逐份复制校验加密发送、逐份清理缓存、取消当前文件后不再启动余下文件；核心测试与双包构建/lint通过。仍待真实相册多选/URI授权/失败后重试设备验收，未实现动态设备目标。
- P1 Android v0.1.56：账号页新增自动剪贴板同步开关（仅布尔偏好持久化；关闭时停止本机自动发送并阻止来文自动写回，手动发送/文件不受影响，排队写回也复查开关）；新增清空加密历史按钮；系统文件选择器发送副本改为保留安全原文件名、后台流式4GiB上限并无论成功/失败清理缓存。核心测试/双包构建/lint通过；仍待真机/模拟器实测开关与历史清理。
- Rust v0.1.52：文件发送增加协作取消（等待续传确认期间也检查）、GUI单工作者队列/真实进度条/取消当前发送/失败重试/取消后显式继续；Rust与Kotlin接收端允许同一连接以相同元数据重发同一传输ID，关闭旧句柄沿用对齐.erci-part。Rust新增取消后同连接续传回归通过（22项）；GUI控制只完成编译/核心测试，桌面人工点击待验收。
- Android v0.1.57：平台Direct Share动态目标仅发布已认证在线设备，断开/停止撤回；分享Intent根据EXTRA_SHORTCUT_ID定向发送，离线明确拒绝且不改投。新增定向文字/文件三设备回归并修复Kotlin拨号入口“已有连接就拒绝新设备”的多设备根因。真实模拟器+Rust配对后dumpsys shortcut确认erci-share-设备ID、SHARE_TARGET类别、目标Activity和标签；停止服务后目标清零。未在系统分享面板人工点击确认实际投递。
- 多设备文件默认发送（Rust v0.1.53 / Android v0.1.58）：默认向全部已认证在线设备逐台发送，定向分享仍只到选中设备。取消且尚未发送任何设备返回取消错误；已有设备完整收到后取消其余设备按部分成功处理，GUI不把当前文件重新排队以免给成功设备制造重复文件。Rust真实三节点广播收件测试通过，另修复同对端并发拨号写表去重。Rust GUI进度条改为消费真实分块事件而非仅0/100；桌面人工点击取消/重试待验收。Android三节点默认广播+定向发送回归通过。
- Android v0.1.59：加密历史每条新增“删除”，核心重新加载、移除匹配项、重新AES-GCM加密原子落盘；删空删除文件，不存在或错误密钥不伪报成功；新增历史删除回归（历史3项、账号9项、Rust互通1项通过）。双包构建/lint通过，页面真实点击待设备验收。
- Rust v0.1.53预览包新增用户级`install.ps1`/`uninstall.ps1`：默认 `%LOCALAPPDATA%\ErciLink`、开始菜单快捷方式、可选右键菜单，不要求管理员、不递归删用户文件。临时发布布局冒烟安装/版本读取/快捷方式校验/卸载清理通过；不是MSI、不含自动升级。
- 发布同步：GitHub预发布 `v0.1.59`（Android arm64/模拟器双APK）与 `rust-v0.1.53-preview1`（Windows x64预览包ZIP，含安装脚本）已上传资产并核对状态均为uploaded；均为debug/便携预览，不是正式签名商店包或MSI。源码推送曾网络失败，后HTTP/2同步到ad4e87e及提交后的文档更新。
- 多设备并行流（Rust v0.1.54 / Android v0.1.60）：默认广播不再逐台等待，每台在线设备独立并行加密流；Android最多4条并发、其余排队，取消仍共同生效。同一文件发给多台时transfer_id相同，确认队列改为“对端ID|传输ID”隔离，接收端和分块线格式不变。Rust完整23项与Android核心13项回归继续通过、双端构建/lint通过。仅实现跨设备并行；单台设备内部仍为1MiB单流，未声称单连接多流加速或吞吐基准。GitHub预发布`v0.1.60`双APK与`rust-v0.1.54-preview1`ZIP已上传并查询均为uploaded，源码babb49b已推送；之前v0.1.59/v0.1.53预发布保留。
- 桌面 UI v0.1.55：重构 `desktop-rs/src/gui.rs`，默认窗口760×860；深色品牌头部+状态胶囊，连接/文字/文件三张主卡片、两列账号输入、独立进度/暂停/失败提示卡、默认折叠的全宽设备设置与加密历史入口、统一圆角/描边/按钮层级。保留原回调与设置可编辑性，不改协议。实际启动截图验收首屏、滚动文件区、展开设置、展开历史；视觉证据 `docs/m45/assets/desktop-ui-v0.1.55-home.png`。
- 桌面 UI 与启动体验 v0.1.56/v0.1.57：用户反馈顶部深色大底框像“黑框”，已改为浅色品牌卡片与浅底状态胶囊，验证截图为 `docs/m45/assets/desktop-ui-v0.1.56-home.png`（仅客户区，不带窗口阴影黑边）。随后确认用户实际指启动时附带黑色控制台：Release 改为 `windows_subsystem="windows"`，PE Subsystem=2；实测普通启动仅 `ErciLink · Rust` 主窗口与 winit 内部16×16事件窗口，无控制台窗口、无子控制进程。带参数 CLI 通过 `AttachConsole(ATTACH_PARENT_PROCESS)` 保留 `--version` 输出和安装/卸载退出码。CUA窗口截图受egui `WINDOW_CHANGED`影响，使用非前台Win32 PrintWindow与UIA树确认，不将此归为功能缺陷。
- 桌面 UI v0.1.56：按用户反馈去掉深色（近黑色）顶部大底框，品牌头部改为浅蓝白底、细浅蓝边框、蓝色圆形E标志、深色标题与浅色状态胶囊；状态胶囊使用浅红/浅绿/浅蓝底配深色文字。改用 `PrintWindow(...PW_CLIENTONLY|PW_RENDERFULLCONTENT)` 截取760×860客户区，验收图 `docs/m45/assets/desktop-ui-v0.1.56-home.png` 不再包含DWM黑边；替换旧v0.1.55深色验收图。release构建成功，实际启动截图核对。
- 桌面 UI v0.1.58：现代无边框窗口，移除系统标题栏/外框，使用应用内自绘88点浅色品牌标题栏：蓝色标志、名称/版本、固定尺寸浅色状态胶囊、自绘最小化/关闭按钮；标题栏整条区域可拖动，托盘/单实例唤起取消最小化，右下角三角握柄拖拽缩放；内嵌滚动区与左右18点留白，默认800×880、最小680×700。实际启动窗口外尺寸与客户区均800×880，界面截图`docs/m45/assets/desktop-ui-v0.1.58-borderless.png`。拖动、缩放和自绘按钮真实鼠标点击尚未人工验收；协议与业务状态未改。
- 桌面 UI v0.1.59：参考 cutsame 源码 `lib/main.dart` 的 Material3 绿色种子色及首页布局，改为近白 surface、浅绿灰卡片、绿色主操作、低对比圆角描边；无边框标题栏缩为52点精简样式，正文顶部新增本机状态卡（设备名、运行状态、通道版本）。客户区实际截图 `docs/m45/assets/desktop-ui-v0.1.59-cutsame.png`，启动进程已清理；未改动传输协议与功能。
- 桌面 UI v0.1.60：按用户要求将窗口主背景与标题栏改为纯白 `#FFFFFF`，保留 cutsame 浅绿卡片、绿色按钮、52点无边框标题栏与本机状态卡。实际启动客户区 800×880；截图背景取样与标题栏取样均为 RGB(255,255,255)，验收图 `docs/m45/assets/desktop-ui-v0.1.60-white.png`。未改协议。
- 桌面 UI v0.1.61：进一步将内容卡片、普通状态条、输入框和折叠栏的静态底色也改为纯白；绿色仅用于按钮、图标、状态胶囊与悬停/选中。实际客户区与卡片像素取样均RGB(255,255,255)，截图`docs/m45/assets/desktop-ui-v0.1.61-white.png`。未改协议。
- Android v0.1.61 端到端实测与修复（2027-01-01，AOSP Android14 API34模拟器）：Photos实际分享图片、Chrome实际分享链接→通用Erci目标→确认→Rust收件摘要一致；Files/IntentResolver发现直达目标未出现，反编译确认缺少静态share-target XML且元数据不在MAIN Activity，补齐`res/xml/erci_share_targets.xml`、主入口元数据、自定义category并对齐快捷方式Intent/Activity后，原生分享面板实际显示“发送到 E2E Rust Peer”，点击定向确认后Rust收到文件SHA‑256一致。剪贴板实测发现一次复制回调两次导致重复发送，以及回写后回声再次发回；改为时间窗摘要去重后复测一次复制一条、Rust→Android无回传。熄屏Asleep期间远端文字/文件仍收到，解锁粘贴成功；Wi‑Fi/转发断开后服务存活并自动重配对。OEM省电/剪贴板豁免及真实物理Wi‑Fi仍待真机；详见`docs/m45/01-Android-E2E-验证记录.md`。

- 真机 E2E（2027-01-01）：真实 Redmi 2510DRK44C / Android 17 / HyperOS V816 无线 ADB 测试；Gallery/Mi Browser/MI File Manager 普通分享实际到 Rust，HyperOS 后台剪贴板自动收发与回声抑制通过，熄屏 Dozing/Keyguard 期间收文字/1.23MB文件且摘要一致、写回剪贴板解锁后可粘贴。发现 Android17 16KB页原生库对齐警告；MIUI定制分享面板不展示直达设备行（快捷方式已登记）；敏感标记过滤未独立判定；未做Wi-Fi切换。详见 docs/m45/02-Xiaomi-HyperOS-真机E2E-验证记录.md，已恢复默认小米输入法/账号并清测试数据。
- 凭据长期加密保存 v0.1.62：Rust桌面端账号密码整体以 Windows DPAPI（当前用户+应用熵）加密写入`protected_credentials`，不再明文/不清空运行中密码，重启自动解密恢复并启动配对。隔离LOCALAPPDATA真实release启动验收通过，配置JSON不含账号/密码；DPAPI unit tests覆盖密文往返、篡改拒绝、JSON无明文。Android端新增AccountSecretStore：Android Keystore不可导出AES-256密钥+AES-256-GCM，应用私有SharedPreferences只存密文，旧明文账号迁移后删除；打开页面/START_STICKY重建时恢复凭据并自动启动，密码框保留掩码。Android v0.1.62编译/双包/lint/core 13 tests通过，Keystore跨进程恢复尚未在真机复测（验收时手机已断开）。传输层保持原AES-256-GCM端到端加密，文件SHA-256校验；不改变协议。

- 桌面 v0.1.63：无边框自绘关闭按钮直接隐藏到系统托盘，后台服务/传输队列/剪贴板继续；Alt+F4同样隐藏，托盘退出或系统托盘不可用时才退出。实测关闭后进程仍存活、窗口不可见；再次启动后同一PID恢复窗口。托盘图标改绿色主题。

- Android v0.1.63：修复 Android 15+ 强制 edge-to-edge 下跨设备自动配对页返回按钮与状态栏/挖孔重叠。根布局应用 systemBars+displayCutout Insets（API30+），旧版使用兼容 insets；保留整屏渐变背景。真机 Redmi Android17/HyperOS 实装验证：返回按钮 bounds 由[54,30][186,162]变为[54,174][186,306]，状态栏下方无重叠，底部手势导航也避让。双包/lint通过，核心测试13项通过。真机截图 docs/m45/assets/android-v0.1.63-insets.webp。

- Android v0.1.64：补修设置首页及词汇/语音/AI二级页共用 ScrollView 根布局的 WindowInsets 安全区。真机 Redmi Android17/HyperOS 实装 v0.1.64 验证：返回箭头 bounds 由[48,18][192,150]变为[48,162][192,294]，标题由[204,48][1108,119]变为[204,192][1108,263]；状态栏/挖孔和底部手势条均无重叠。真机截图 docs/m45/assets/android-v0.1.64-home-insets.png。双包构建/lint通过。

- Android v0.1.65：全量审计 Activity 后新增共享 SystemBarInsets.applySystemBarInsets，模糊拼音页与记忆管理页独立根布局也应用状态栏/挖孔/导航栏安全区；设置首页改走同一 helper。真机 v0.1.65 验证：模糊拼音返回键[54,195][186,327]、标题[186,219][970,303]；记忆管理返回键[54,174][186,306]、标题[186,198][970,282]，两页均避开顶部挖孔和底部手势条。截图 docs/m45/assets/android-v0.1.65-fuzzy-insets.png 与 android-v0.1.65-memory-insets.png。双包/lint通过。

- Android v0.1.66：语音识别启动优化。离线 Paraformer 模型空闲保活由30秒延长到10分钟；键盘可见约1.2秒后后台调用 VoiceController.warmUp()/AsrService.prepare() 预热，仅加载不录音、不弹层、不越过安全输入限制；真实点麦克风时若仍在加载，startListening排队在prepare之后。键盘隐藏或 onTrimMemory >= RUNNING_LOW 且无录音时释放模型；识别线程按CPU动态2..4。双包/lint通过（0 errors/86 warnings）。未做真机前后耗时测量，不宣称具体加速倍数。
