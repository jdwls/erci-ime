# TinyASR 中文识别 + 本地词典：实现与验证记录

- 日期：2026-01-02
- 版本：Android v0.1.67 / versionCode 1067（已安装到真实Redmi并完成部分运行时验收；完整真实语音上屏与冷启动定时仍未完成，见下）
- 方案：[03-TinyASR中文语音与词典实时纠错技术方案.md](03-TinyASR中文语音与词典实时纠错技术方案.md)

## 已实现

1. **官方 TinyASR 中文流式原生引擎**
   - 官方 dkaraush/tinyasr 纯 Rust 源码固定在 `asr/third_party/tinyasr`，Apache-2.0。
   - 中文模型 `zh.tzf.gz`（37,248,428B，官方 LFS SHA-256 校验一致），解压49,852,403B；配套Silero VAD解压2,204,103B。
   - Rust Android arm64/x86_64静态库编译成功；C JNI桥生成了两个ABI的`libtinyasr_jni.so`（约7.98MB/7.88MB），ELF LOAD对齐0x4000=16KB，zipalign 16KB验证通过。
   - JNI导出版本、错误、创建/销毁、新会话、push、finish、free；push/finish返回UTF-8事件JSON字节避免JNI修改版UTF-8问题。
   - Kotlin `TinyAsrProtocol/TinyAsrEngine/TinyAsrNative`：提取资产、长度校验、CPU 1–4线程、`zh-Hans`固定中文、每听写独立session。

2. **AsrService 双引擎与流式上屏**
   - AIDL增加`startListeningWithContext`，旧方法保留；VoiceController传本次词典title/description/caption/score。
   - 默认`tinyasr`；回退键为应用私有`SharedPreferences("erci_asr_engine").engine="paraformer"`。旧Paraformer代码/资源尚未删除。
   - Tiny录音线程把20ms PCM16转float直接push；commit→最终句`onFinal`，partial(open+tail)→composing `onPartial`；停止/松手调用finish取最终Commit，不提交尾部partial；取消不finish、直接free，丢弃迟到事件。
   - 取消/释放等待录音线程上限从1.5s增为10s，避免Tiny push中的整上下文重解码尚未返回就释放native模型。
   - 保留v0.1.66键盘可见后1.2s预热、10分钟空闲保活、内存压力释放。

3. **本地加密词典与界面**
   - 设置首页“输入法”新增“语音词典”入口；新Activity支持添加、编辑、删除、启用/停用、置顶、显式别名和可选置顶同音；状态、条数和安全区提示。
   - `VoiceLexiconStore`：Android Keystore不可导出AES-256密钥、AES-256-GCM整库加密保存到应用私有SharedPreferences；保存失败不回退明文；损坏返回空；最多10,000条。
   - 每次新听写读取词典一次；title最高优先最多3个置顶词，description权重≥3的术语至多512字符，caption最近稳定文本≤256字符，原文明文仅在进程RAM/ Binder传递，不写日志或扫描磁盘。
   - `VoiceLexiconCorrector`纯Kotlin：显式别名最长匹配；预览仅应用高权重别名，减少草稿闪烁；终稿可选同音只对置顶(weight=5)且开启的条目，逐字需有合法相同无声调读音、等长、非已保护常用词；保守保护数字/英文/已有词典正确写法。显式别名可信，自动同音改动受单句≥3且≤8字符预算限制，超限整句不改。
   - 离线汉字读音表由pypinyin 0.56.0构建期生成（MIT，运行时无Python），覆盖CJK基本区、扩展A、兼容区，支持多音字。

## 已完成验证

- `:core-engine:test`全通过（83项，其中词典纠错7项覆盖最长别名、开关、同音置顶、常见词/数字保护、整句预算、预览保守、多音字）。
- `:asr:testDebugUnitTest` 4项全通过（真实org.json仅test依赖）：native风格的commit/replace/partial/eou、中文无空格与英文有空格、未知事件/空词、非法JSON。
- `:core-account-link:test`通过；Android arm64真机APK和x86_64模拟器APK构建成功；两套lint均为**0 errors / 93 warnings**。新增警告为词典UI硬编码文本的SetTextI18n等，无加密/JNI内存安全lint错误。
- APK检查：实际包含`lib/arm64-v8a/libtinyasr_jni.so`、`assets/tinyasr/zh.tzf`、`assets/tinyasr/silero_vad.onnx`。发现并修复AAPT自动gunzip去后缀导致运行时二次GZIP打开失败的问题。
- 主机原生探针（Windows x64 4线程，官方同款Rust源/模型）：
  - 模型冷加载430–668ms（PC，不是Redmi数据）；free约12–17ms。
  - 非空首partial 147–192ms（探针把WAV快于实时灌入，不能直接当真实麦克风延迟）。早期partial从“太平洋。”逐步修正到整句，证明不能对未稳定草稿做同音大改。
  - 官方仓库外现有sherpa测试素材`zh.wav`最终识别：`开放时间早上9点日下午5点。`；增补中文context hint后仍把“到”识别成“日”。说明TinyASR最终准确率确有可能低于Paraformer，context bias也不是强制纠错。

## 真实 Redmi 运行时验收（2026-01-02）

设备：Redmi 2510DRK44C / Android 17 / HyperOS V816。无线调试换新端点后经 `adb mdns services` 发现并连接，不是模拟器。使用 `adb install -r` 从 v0.1.66 覆盖升级到 v0.1.67（1067），保留原应用数据。

### 已通过

- **安装与版本**：设备 `versionName=0.1.67 / versionCode=1067`；包体72,263,316字节，sha256 `F5DEA998FDFB2ACB83E3CC1BF602E34CD3739B41CC7A07510490FB317D432A2F`。
- **首次资产解包**：实际生成 `files/models/tinyasr/zh.tzf` 49,852,403字节、`silero_vad.onnx` 2,204,103字节，与内置公开资产精确匹配；APK中确为无后缀解压资产。旧Paraformer三文件仍保留，无数据误删。
- **TinyASR原生预热**：键盘编辑后 `com.erci.ime:asr` 进程常驻，PID 27548；日志缓冲区未返回应用级计时输出，但原生进程RSS由无到有并维持约170–190MB，随后系统/原生行为回落至约103MB，证明预热绑定与原生加载路径实际运行。不得把PC 430–668ms当作手机冷加载。
- **热态内存采样**：ASR预热后 `dumpsys meminfo`：**TOTAL PSS 111,193KB、TOTAL RSS 189,868KB**；长按录音期间 `:asr` RSS约198,584KB。仅单次采样，不含耗电、温度和持续5分钟压力。
- **真实麦克风启动/收尾**：在原默认小米IME下临时切换Erci IME，浏览器地址栏显示Erci键盘；确认RECORD_AUDIO granted。长按宽空格（约2秒）——不是普通点击——`dumpsys activity services` 出现 `AsrService isForeground=true foregroundId=1001 types=0x80`；实机截图语音浮层显示“松手结束/取消/翻译/搜索”。松手后等待，浮层自动隐藏且 `:asr` 仍常驻；没有崩溃/ANR/残留输入文字（纯静音所以合法为空）。
- **词典UI安全区**：从设置首页滚动进入“语音词典”，返回键/标题在状态栏下，新页正常，无状态栏重叠。
- **词典加密落盘**：通过Erci键实际录入测试条目 canonical=`ErciLink`、alias=`AirSiLink`、category=`App`（默认置顶、同音关闭），点击保存显示“已加密保存：ErciLink”，列表“共1条/已启用1条”。Root权限不可用，使用 `run-as` 读应用私有 `shared_prefs/erci_voice_lexicon.xml`：约397字符，只有字段`payload_v1`一长串Base64密文，**不包含canonical或alias明文**。
- **词典重启恢复**：`am force-stop com.erci.ime` 杀主进程及`:asr`；再次启动设置进入语音词典，列表仍显示“共1条”和`ErciLink [置顶] / 别名：AirSiLink · 类别：App`，证明Keystore解密与重载路径实际可用。
- **恢复现场**：测试后已设回原默认小米输入法，删除仅由本次创建的测试词典加密Prefs文件（开始测量时词典为0条），清理 `/data/local/tmp/erci_zh_test.wav` 与手机临时截图，断开ADB。安装的v0.1.67与旧模型文件保留。

### 尚未验证/不能声称

- **真实语音上屏未验收**：手机处于安静环境，自动朗读尝试用 `tinyplay` 经扬声器回放标准中文WAV失败（shell无权打开 `/dev/snd/pcmC0D0p`）。因此真实麦克风“有声语音→中文partial→最终提交”的端到端尚未有人声输入证据；主机真实WAV解码是当前中文输出证据，不能冒充Redmi语音结果。
- **冷启动/首字幕/终句延迟未测到有效值**：一次自动冷加载轮询落在非编辑区，`mInputShown=false`且未启动`:asr`，该次数据作废。之后手机进入安全锁屏且自动唤醒立即Dozing，尊重用户锁屏没有尝试绕过。故尚无“冷加载ms / 开口到首partial / 松手到终局上屏”的真机数字。
- **未验证耗电/温升/连续听写5分钟/内存压力释放**；未验证Android系统杀`:asr`后真实重预热与大负载取消，只完成以上短测和主机free测试。
- 人工听感上，主机WAV已见TinyASR把“到”识别成“日”且context hint未纠正，说明准确率是风险；正式默认前应补真机A/B。目前默认Tiny是已批准实现，不是已证明准确率胜过Paraformer。
- 词典管理未实现CSV导入导出、误纠反馈入口；自动同音仍可能误伤未列出的普通同音词，故默认关闭且只允许置顶显式开启。明文上下文经Binder到同应用:asr进程RAM，不落盘。
- 小型语言模型已被用户否决；本版本无LLM/云接口，不删除旧模型，回退为应用私有偏好`erci_asr_engine`=`paraformer`。
- 模型与pypinyin许可/归属已保留。提交 `51113eb` 已推送 `origin/main`；预览Release发布状态以最终交付说明为准。

## v0.1.68：语音模型信息页同步

- 用户实机截图显示设置→“语音转文字模型”仍是旧Paraformer标题和227.6MB说明，容易误以为TinyASR未启用。修正 `SettingsActivity.buildVoiceModelCard()`：读取与 `:asr` 相同的私有回退偏好，默认展示 **TinyASR 中文 · INT4（官方 zh-Hans，CPU实时流式）**；先明确回退，然后才选旧Paraformer卡。
- Tiny卡片动态校验 `zh.tzf` 精确49,852,403字节、`silero_vad.onnx` 精确2,204,103字节；就绪时显示中文模型47.5MiB＋VAD2.1MiB＝49.6MiB（二进制MiB），未解压时明确提示“随应用内置，首次键盘显示后解压，无需联网下载”。旧模型文件存在时只附加“仅内部回退开关启用时使用，当前非默认”说明，不再展示为当前引擎。
- v0.1.68 / versionCode1068，双包构建成功，lint均0 errors/93 warnings；真机 `adb install -r` 成功，设备确认 `versionName=0.1.68 / versionCode=1068`，安装后默认输入法仍为原有小米IME。尝试打开页面截图时无线ADB立即offline且重连被拒，因此该页最终真机截图未取得；页面文字/布局由编译与代码验证，不把截图冒充已复核。
- v0.1.68真机APK：72,159,313字节，sha256 `A32C48E78DC3DD37A597EE988E1C0BB9AA053BE4B75672B8ACFBC7AE461E6500`；模拟器APK：72,368,376字节，sha256 `0D1C8B48B4BB06AF49F6E057CCADF323148D30656F082D368F87F90878D442C7`。
