# TinyASR 中文识别 + 本地词典：实现与验证记录

- 日期：2026-01-02
- 版本：Android v0.1.67 / versionCode 1067（待真机实装验收）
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

## 尚未完成/风险

- **Android真机运行未验证**：无线ADB 192.168.0.155:45613多次连接超时，测试期间只列出未操作的模拟器。因此尚未实测Redmi上的APK实装、JNI加载/中文录音上屏、词典加密保存/重启恢复、预热/冷启动/首字幕延迟/内存/耗电。
- 不得把主机430–668ms加载或147–192ms探针partial写成Redmi实测；须手机恢复连接后完成。
- 词典管理未实现CSV导入导出、误纠反馈入口；自动同音仍可能误伤未列出的普通同音词，故默认关闭且只允许置顶显式开启。
- 小型语言模型对比已经被用户否决；本版本没有LLM、没有云接口，也没有删除旧模型或自动降级回Paraformer。回退当前为内部偏好开关。
- 模型与pypinyin许可/归属已保留。提交和发布状态以最终交付说明为准。
