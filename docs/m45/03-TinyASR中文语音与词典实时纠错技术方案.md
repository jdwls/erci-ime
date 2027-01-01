# TinyASR 中文语音识别与本地词典实时纠错技术方案

- 状态：**v0.1.67 首版已实施并完成部分真机验收；实现/真机证据及剩余验证见同目录 04-TinyASR实现与验证记录.md**
- 日期：2026-01-02
- 适用端：Android ErciLink 二词输入法（arm64 真机优先，x86_64 模拟器可选）
- 目标引擎：TinyASR `dkaraush/tinyasr`，Apache‑2.0
- 决策：本阶段只做 **ASR + 词典**，不引入本地上下文 LLM，不做生成式改写

## 1. 目标与非目标

### 1.1 目标

1. 用 TinyASR 中文 INT4 包替换或并行验证当前 238.6MB Paraformer 离线链路，降低模型体积、冷加载时间和内存。
2. 利用 TinyASR 原生流式输出改善实时字幕，不再靠不断重跑离线模型生成预览。
3. 本地词典通过两层生效：
   - 解码前/解码中的 TinyASR context bias，让联系人、地址、术语更容易被正确识别；
   - 提交前的确定性文本纠错，仅在规则明确命中时替换。
4. 词典、音频、草稿、最终文字全部留本机，安全输入域禁用。
5. 与现有 `:asr` 独立进程、麦克风权限、前台服务、App 浮层、输入控制器、取消和重试行为兼容。

### 1.2 非目标

- 不保证 TinyASR 最终中文准确率高于当前 Paraformer；这是以少量准确率换取体积、实时和资源开销的路线，必须 A/B 后确认默认引擎。
- 不提供开放式语义改写、语法润色、摘要或跨句自由纠错。
- 中文以外语种、语种识别 `tinylid`、长文分段 `tinypar` 首期不打包；语种固定中文。
- 不纠正用户手工键入的文字，不改已正式提交的历史文字，不处理数字/金额/账号的自由猜测。
- 不合入第三方社区微调模型，不引入 AGPL/非商用模型或来源不明的权重。

## 2. 总体架构

```text
输入法主进程 :ui
  ErciImeService / VoiceOverlay
        │ 现有绑定、权限、candidate/commit、UI 状态
        ▼ AIDL IAsrService（扩展词典上下文与版本）
独立语音进程 :asr
  AsrService
    ├─ Command / Session 状态机（保留）
    ├─ TinyAsrEngine.kt ── JNI ── libtinyasr_jni.so
    │                              └─ libtinyasr.a + 中文 zh.tzf + Silero ONNX
    └─ 仅稳定结果进入词典保护器
主进程 :ui
  VoiceLexiconStore（加密持久化，Keystore AES-GCM）
  DictionarySelector（按权重、类别、最近使用选上下文）
```

保留独立 `:asr` 的边界：主进程不加载声学模型；`AsrService` 继续负责录音权限、音频源、前台服务、取消、空闲释放。TinyASR 的 C API 是原生库，不能冒充成当前 `OfflineRecognizer` 直接替换 Kotlin 类，需要 JNI 层。

### 2.1 Android 原生构建

- 新增 `asr/native/tinyasr-jni` Rust crate，依赖固定版本的官方 tinyasr。
- 官方 C API 构建：`cargo build --release --features c-api --target aarch64-linux-android`，链接 NDK28 的 clang；x86_64 模拟器同法。
- JNI 只暴露加载、创建/更新会话、push PCM、finish、cancel、free；Rust panic 在 FFI 边界 `catch_unwind` 转为错误码，禁止跨语言 unwind。
- 当前开发机只有 Windows Rust target，实施前安装 Android target；产物 `libtinyasr_jni.so` 按 ABI 打包。
- 保留现有 Sherpa/ORT 作为可回退引擎；确认 TinyASR 稳定前不删除旧模型和 AAR。

## 3. TinyASR 接入设计

### 3.1 中文模型与资产

| 文件 | 压缩大小 | 解压大小 | 必需 |
|---|---:|---:|---|
| `zh.tzf.gz → zh.tzf` | 37,248,441B | 49,852,403B | 是 |
| `silero_vad.onnx.gz → silero_vad.onnx` | ~1.94MB | 2.20MB | 是 |
| `tinypar.tpar` | 0.71MB | 0.81MB | 否，首期不用 |
| `tinylid` | — | — | 否，中文固定 |

建议首版将两个必需压缩资产随 APK 提供，实现“装完即可离线用”。首次启动校验大小与 SHA‑256，解到 `filesDir/models/tinyasr/`，先 `.part`，校验/成功加载后原子改名；失败清理临时文件并按现有模型错误提示重试。保留官方 LICENSE/NOTICE 与必要归属说明。

首版解压约52.06MB；若额外保留下载压缩包峰值约91.24MB。替换当前240.65MB模型后净闪存减少约188.6MB（不含新增 `.so`）。若与旧 Paraformer 并行，模型仍占约292.71MB。

### 3.2 生命周期与预热

- 保留 v0.1.66 策略：键盘真正可见后延迟约1.2秒后台预热；安全输入域、无权限不预热。
- `tinyasr_load_file(zh.tzf, silero_vad.onnx)` 只在 `:asr` 命令线程；创建模型后 `tinyasr_set_threads` 按设备快核数量设置2–4。
- 不启动录音、不弹浮层，直到用户点麦克风/按住空格。
- 加载后空闲保活10分钟；键盘隐藏/终止输入可释放资源，`RUNNING_LOW` 以上内存压力且未录音时释放；系统回收进程后下次预热冷加载。
- 开启新听写：以固定语言码（按官方 `models.json` 确认，中文模型使用其声明代码）创建 `tinyasr_session`，注册本次上下文，再 `tinyasr_session_push`。停止：`finish` 等待最终事件；取消：直接释放会话，不提交任何草稿。

### 3.3 音频与事件

- 输入继续单声道16kHz PCM，录音短样本 `/32768` 转 float，放入预先分配缓冲，避免每20ms分配对象。
- TinyASR 自带 Silero VAD/eou；Tiny路径**不再**同时运行 Java 外层 Silero `.ort`，否则双重端点可能截断词语、重复延迟。旧 Paraformer 路径保留原 VAD。
- `push/finish` 返回 JSON 事件数组：
  - `commit`：加入当前句已确认缓冲；
  - `partial`：open/tail 仅更新预览，不写正式提交；
  - `replace`：用更高准确度全文替换当前句预览/缓冲，仍需经过词典保护器；
  - `eou`：句末；只有句末、显式停止或最大句长切分才正式提交。
- JSON解析器用固定 schema + 单测，仅读取文本/join/时间/p/eou等字段；忽略未知字段。事件在后台线程合并，onPartial/onFinal 最终仍切回现有主线程路径。

### 3.4 上屏语义

为兼容现有 `InputController.showVoicePartial/commit`：

1. 收到部分结果 → 维护整句 `preview = committedWords + open + tail`，只刷新 composing 区。
2. 句末/停止/强制切句 → 得到 `finalSentence`，执行词典最终修正，再通过现有 `onFinal` **一次提交整句**，替代 composing 草稿。
3. 禁止看到每个内部 `commit` 就立即写输入框，否则稍后的二遍 `replace` 无法撤回已提交的字。
4. 取消或切换输入框：丢弃 composing 草稿和 native session；已提交的上一句不回滚。
5. 当前 UI 的“结果停留700ms后收起”保持；错误重试新建 session。

## 4. 词典系统

### 4.1 数据模型

```kotlin
data class VoiceLexiconEntry(
    val id: String,
    val canonical: String,          // 必须保留的正确词，如“二词输入法”
    val aliases: List<String>,      // 可选：明确错形，如“二词书入法”
    val reading: String?,           // 可选：训练前确认的拼音/读音键
    val category: String,           // contact/place/org/jargon/other
    val weight: Int,                // 1..5，最高为置顶
    val autoHomophone: Boolean,     // 是否允许确定性同音校正，默认 false
    val enabled: Boolean,
    val lastUsedAt: Long
)
```

- 主进程 `VoiceLexiconStore` 持久化，条目内容用 Android Keystore AES‑GCM 加密，沿用现有本机密钥/Vault模式；列表可加密数据库或加密JSON，键值只存ID/顺序等必要元数据。
- 首期上限建议10,000条；单条 canonical 1–32字符、仅中文/字母数字与有限符号；alias 去重；禁止控制字符、换行、超长上下文注入。
- 无网络同步、无遥测；日志只记录条目数量、匹配长度/类别枚举，不记录词典正文、联系人、别名或音频文本。

### 4.2 选择与上下文预算

每次新 session 由主进程选择并发送到 `:asr`，明文仅驻留进程内存、不写快照：

- 排序：置顶/最近使用/用户权重高的优先；按当前 `EditorInfo.inputType`、应用包名有可选类别偏好，但不读取宿主私密内容。
- 分槽预算先保守：`title` 建议≤64字符（最重要的1–3个联系人/专名/当前对话主题）；`description`≤512字符（领域术语，最多约40–64条）；`caption`≤256字符（当前稳定口语稿/主题提示，短句）。
- 不用整本词典灌入 context；低相关词会造成误偏置和无效解码成本。超预算的词典仍可参与提交前确定性规则。
- 分值初始用官方默认 `score=1.5` 起测；界面不暴露随意调高的大分值。离线实验比较1.25/1.5/1.75及分槽长度，以误纠率约束确定，不凭感觉固定为“最优”。

### 4.3 解码偏置

调用官方 `tinyasr_session_set_context(s,title,description,caption,score)`；它从原始文本偏置常见的一词素词会自动过滤。标题/联系人名用于高优先，领域列表作描述，最近稳定文本作caption。仅“提示模型更可能选这个词”，不承诺必出。

### 4.4 提交前确定性纠错（无LLM）

只在 TinyASR 的稳定 commit / finalSentence 上执行；默认预览只展示 ASR 原生 partial，最多只对“显式锁定别名”做去抖后的预览替换，避免字幕闪烁。

#### 规则优先级

1. **用户显式 alias → canonical**
   - 最明确、最高置信。如用户定义“二词书入法 → 二词输入法”。
   - 用词典Trie一次扫描、最长匹配优先、不重叠；只在相同字符边界替换。
2. **TinyASR 解码偏置**
   - 让各类专名尽量在声学结果里直接正确出现，是最自然的“上下文修正”。
3. **同音强制项（可选）**
   - 仅当 `autoHomophone=true`/置顶，且 ASR span 与 canonical 等长，二者某个读音完全相同的无声调拼音序列，observed 不是高优先保护词，且不涉及单个孤立汉字/纯数字/英文缩写时，才替换。
   - 多音字用词表/现有拼音资源枚举，必须存在一个合法读音匹配；不能靠粗略拼音编辑距离随意替换。
   - 首版默认关闭全局自动同音，只允许按条目显式开启。
4. **不做的事**
   - 不做任意编辑距离替换、整句生成、同义词扩写、数量/金额/日期归一化；
   - 不把“在/再”“的/得”这类高度依赖语义的词用全局规则硬替换；除非用户明确作为alias登记；
   - 每句修正只在高置信规则命中处进行，默认最多改8个汉字或全句20%（取较小），超限全部放弃并保留ASR原文，记录不含文本的计数供诊断；
   - 数字、电话号码、金额、百分比、英文型号、URL、标点默认受保护；用户置顶姓名可走显式alias不受单字保护，但也只能等长替换。

#### 示例

- 词典 canonical `邢嘉琪`，TinyASR原始 `邢家奇`；读音同为 `xing jia qi`，条目置顶且开启同音校正 → 替换为 `邢嘉琪`。
- 词典 canonical `二词输入法`，alias `二词书入法` → 即使读音/切词不一致也按显式alias修正。
- 词典有 `示例软件`，ASR原文 `示例软件` 已正确 → 不修改。
- ASR原文 `示例软件版本`，只替换完整span，不把其中“示例”拆掉配其它词。
- ASR原文含 `10000元`，即便词典有相似发音词条也不改数字/单位。

### 4.5 正确率保护与可解释性

- 续写/commit后保留 `rawText` 与 `correctedText` 仅内存对照（不上传）；调试构建可输出“命中条目ID/规则类型/替换个数”，正式日志不输出文字。
- 用户可在听写结果短暂停留或设置页查看本次是否用到词典；误纠可长按该条词典禁用/删除该alias。首期先提供词典总开关和条目开关，反馈UI可第二阶段。
- App主进程通知词典变更：递增 `lexiconVersion`，新session取新快照；正在进行的session不热改已提交文字，下一步生效。

## 5. 与现有界面的关系

- 新增“语音词典”入口（设置或 ErciLink 语音设置内）：添加术语、分类、权重/置顶、别名、允许同音、启用开关、删除/清空；提供CSV导入导出（用户主动选择，文件仅本机）。
- 不改加密传输协议。语音识别结果作为普通输入文本存在；是否加入 ErciLink 历史仍由现有历史开关决定，词典自身不进入传输、不附带到消息中。
- 先保留两套引擎切换用于验证：`极速：TinyASR中文 + 词典` 与 `回退：Paraformer`。不让用户误以为 TinyASR+词典 已经在所有场景超过旧模型最终准确率。A/B签字后再决定默认和新旧模型去留。
- 语音输入无障碍/主题/键位/手势保持原样；只替换底层引擎及新增词典页。

## 6. 错误处理与并发

- 原生错误映射现有 `ERROR_MODEL_MISSING/LOAD/AUDIO/DECODE/IO/BUSY/PERMISSION`；不输出native长堆栈给UI。
- `:asr` command线程串行处理 prepare/start/stop/cancel/release；原生 session 仅一个活动听写；decode事件不得与free并发，先停push/finish，再free。
- 取消后迟到事件用 generation/session id 丢弃，不进入词典或输入框。
- 进程被系统回收：`:asr` 重新绑定时按现有 app 权限和上次引擎配置预热；不会偷偷录音。
- 词典损坏：解密/JSON解析失败时禁用词典并明确提示，不影响ASR基础听写；不自动生成替代词。
- 旧模型/旧VAD资产缺失时不误删；回退路径独立健康检查。

## 7. 隐私与安全清单

- 麦克风权限仅用于听写；无权限不预热模型、不创建session。
- 安全输入域（密码/验证码/禁个人化）不预热/立即取消，不启用词典修正。
- 词典和用户统计以Keystore保护；明文只存在进程RAM；不写日志、不写明文临时文件、不上传。
- 模型下载/随包资产校验hash；只接受官方Apache‑2.0模型/库与声明的Silero VAD；保留许可证。
- JNI边界检查缓冲长度、UTF‑8、JSON大小和错误分配；禁用不受控的模型路径拼接。
- 生成式模型不在本方案内，因此没有LLM自由改写或幻觉式扩写风险；仍保留确定性误纠保护。

## 8. 实施拆分与交付顺序

1. **原生可行性 spike**：固定TinyASR版本/许可；构建arm64+x86_64 JNI；用官方样例WAV完成load→push→finish、输出中文；记录加载时间/RSS，不接UI。
2. **引擎适配**：新增TinyAsrEngine，AsrService按开关选择；打通权限、预热、push/finish/cancel、部分/最终上屏语义；双引擎回归。
3. **词典存储与页面**：加密模型、CRUD、CSV、version通知、预算选择器与单测。
4. **上下文偏置**：AIDL传会话上下文、`set_context`、预算/优先级/最近使用；先测专名命中率。
5. **确定性纠错器**：纯Kotlin无Android依赖模块，alias Trie、最长匹配、保护规则、同音可选、回滚；大量单测和黄金语料。
6. **真机A/B**：同一台Redmi、同一麦克风与文本；对照Paraformer、TinyASR原始、TinyASR+偏置、TinyASR+偏置+alias/同音。记录准确性、首字/终字延迟、加载、PSS、耗电与温度。
7. **默认决策**：仅在真实数据满足验收后切换默认；否则保留双引擎，不删除高准确率旧链路。更新README/计划。

## 9. 验证与验收

### 9.1 自动化

- 纯Kotlin纠错器：正确词不改、alias最长匹配、重叠span、多音字、数字/金额不变、最大编辑数保护、同音开关默认关、截断/异常Unicode不崩。
- JSON事件解析：partial/commit/replace/eou/finish、未知字段、空事件、大数组上限。
- 原生/JNI：两个ABI加载/取消/释放、压力循环无use-after-free、模型损坏错误。
- 现有核心测试、Android双包和lint不回归；旧引擎回退可用。

### 9.2 真机研究指标

用约500–1000字三甲朗读和固定专业术语/联系人测试清单，人工逐字标注，不拿模型输出当金标：

| 指标 | 说明 |
|---|---|
| 原始CER / 最终CER | TinyASR before/after；同时保留原Paraformer对照，不混不同采样集 |
| 专名召回 | 联系人/地址/术语字级正确率，分“偏置前/仅偏置/加纠错” |
| 误纠率 | 原本正确却被改错的比例，分母为正确字符/span |
| 纠错精确率 | 被修改处确实应改的比例 |
| 加载延迟 | 冷启动、键盘预热、内存trim后恢复 |
| 实时延迟 | 首个partial、partial间隔/重写次数、松手到终句提交 |
| 稳定与资源 | PSS/RSS、温度、耗电/小时、5分钟连续听写是否丢事件/卡顿 |

建议门禁：0崩溃；取消0误提交；误纠率不高于1%（首选0，按实测决定）；词典打开必须提升目标专名命中且不使普通句子CER显著恶化；冷/热延迟和内存有明确实测值后再承诺数字。词典本身不保证整体CER提高，若原始TinyASR准确率下降超出用户接受度，产品必须允许回退旧模型。

### 9.3 分阶段验收

- P1：原生库在真机输出中文并正确释放；不接用户键盘默认。
- P2：双引擎功能完整、取消/权限/安全域/预热回归通过。
- P3：词典可管理、加密、增删和版本发布；纯规则测试全通过。
- P4：对照报告齐全，用户决定默认引擎，再发布预览包；未通过不得宣传“本地大模型纠错”。

## 10. 已明确的风险与决策记录

- **准确率风险**：TinyASR官方AISHELL‑1等基准不高于Paraformer‑large，且当前手机量化版本口径不同；必须同音频A/B。
- **无上下文LLM**：只改善词典覆盖的词和显式错误，不修任意语法、同义选择、漏句。用户已选择先不承担额外模型。
- **无“实时重写整句”**：本方案实时性是原生流式字幕；词典修正以稳定commit/终句为准，避免因later replace反复改已上屏内容。
- **TinyASR原生context能力有限**：公开C API只有title/description/caption与统一score，没有逐词概率权重；因此复杂权重靠选择/排序与确定性后置规则，不能假装支持未公开参数。
- **模型许可证**：TinyASR代码与模型Apache‑2.0；保留归属。用户词典与音频不得用于训练或上传。
