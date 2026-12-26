# 第二轮独立评审：ADR-02《桌面端与跨端同步架构》v1.2

> 评审人：独立复审员（未参与 ADR-02 的撰写、也未参与第一轮整改）
> 评审日期：2026-12-13
> 评审性质：第一轮 29 条 findings（RV-02）整改后的**复核**，不是重新评审全文
> 本次**未修改** ADR-02 / DOC-00 / RS-01 任何字节，未写业务代码

## 0. 评审对象与锚点（全部实测，非引用任务书）

| 对象 | 路径 | 字节 | 行 | sha256（实测） |
| --- | --- | --- | --- | --- |
| 待审 | `docs/adr/02-桌面端与跨端同步架构.md` | 159,246 | 1,535 | `75a2a40a1bef3155e4a7df5ea11bcd40c6eb23683bc7e474c31a6b2ed0014842` |
| 第一轮 findings | `docs/review/02-ADR-02-findings.md` | 36,508 | 128 | `ea6a19e79aa693c27627ee2a55b9ad5602695d7a0e6c6f8fe89afe4b8fb26070` |
| 契约 | `docs/00-术语表与全局约定.md` | **60,241** | **629** | **`f96677b5ab5202b5647e605f0e2acfecf7dc7befd5e43cd347715fe0440e2bfd`** |

格式核验：ADR-02 为 UTF-8/LF；代码围栏 **36 个（18 对，全部闭合）**；Mermaid **5 块**（`2.5.4` :789、`2.6.1` :893、`2.7.1` :979、`2.8.2` :1077、`2.8.3` :1108），与附录 C（:1527-1535）声明一致。

**上游锚点已漂移（见 NR-12）**：任务书与 ADR-02 正文（`:11`、`:1478`）把 DOC-00 锚定为 **v0.7 / 59,128B / 626 行 / sha `9C8D729A…`**；但仓库当前文件是 **60,241B / 629 行 / sha `f96677…`**，其 §10 变更记录已到 **v0.8**（v0.8 条目只改 ADR-03 相关：D-09/D-10/D-03/D-08，**未触及 C3**），而 DOC-00 头部"版本"行仍写 **v0.1**。因此下文 §3 的 C3 比对基于**当前文件正文**（= v0.8），并在该前提成立时判一致。

## 1. 结论

**needs_revision**（不通过）。

- 29 条 findings：**已修 21、部分闭环 5、未修 3**（详见 §2）。
- 新发现 **22 条**（NR-01…NR-22），其中 **blocker 2、high 2、medium 8、low 10**。
- 三条必须修的硬项：`NR-01`（`file.progress` 没有 `status` 字段，却用它判定 `Completed`，且引错表行）、`NR-02`（`BOOTSTRAP_TYPES` 三处三种定义，同一条常量自相矛盾）、`NR-04`（配对 pin 双侧落地非原子、`pair.confirm` 无应答，手机侧取消后桌面 pin 无回滚规则）。
- 不通过的直接理由不是"新发现数量多"，而是：**§1.6 登记表 29 行全部声称 fixed，但 3 条正文未改（ADF-06/15/23）、5 条只改了一半（ADF-02/13/14/24/25）**——按第一轮约定的判据，"登记 fixed 而正文未改 = 未修"。

## 2. 逐条闭环表（ADF-01…ADF-29）

判定口径：打开对应章节读原文，不看 §1.6 登记表；证据列给**当前文件行号**。

| 编号 | 级别 | 判定 | 证据（ADR-02 行号） | 残留 |
| --- | --- | --- | --- | --- |
| ADF-01 | blocker | ✅ 已修 | `2.5.2` :749-753（`ikm = DH1‖DH2‖DH3‖DH4` 固定顺序）、:758（"按位置不按 my/peer"）、:760-763（A/B 代入表）、:767（双 JVM 断言）、`2.9.2` :1210-1214（`sessionKey(role, …)`）、`6.2` :1432 | — |
| ADF-02 | blocker | ⚠️ 部分 | `2.4.2` :405（`seq` 注释）、:412（方向语义段）、:419（不变量 4 只校验对端 `seqPeer`）、`2.5.6` :847、`6.2` :1433（用例存在） | 用例断言"乱序/回退帧 → `E1003`"，而规范是 `E2005`（NR-03） |
| ADF-03 | blocker | ✅ 已修 | :443-444（`tokenId`，token 原文不上线）、:501-502（`pairNonce`/`sessionSalt` 32B）、:509（冻结标注）、:521/:819（`proof` 绑 `pairNonce`+`ephPub`）、:525（`PairConfirmPayload` 含双 fingerprint + sas）、:800/:808（时序）、:804-806（桌面确认后落 pin）、:828-835（论证重写 + 6 位码降级）、:1216-1218（`sas()`/`fingerprint()`） | pin 落地原子性与回滚（NR-04） |
| ADF-04 | high | ✅ 已修 | :835（限速键 `(源IP, tokenId)` / `(源IP, 桌面实例)`、计数在服务端内存、冷却 10 分钟 `E2007`、UI 默认引导扫码、首版不做 PAKE）、:92（定位表）、:1456（换机仍被拦的用例） | — |
| ADF-05 | high | ✅ 已修 | :418（`SEQ_EXEMPT_TYPES = {pair.confirm}`）、:423（`keyResolver(type)`、`pair.confirm` 用 `kPair`）、:426（明文 7 类）、:525、:1418（`PairConfirmGoldenVectorTest`） | — |
| ADF-06 | high | ❌ 未修 | :421 `BOOTSTRAP_TYPES = {hello, hello.ack, pair.request, pair.reject}`（4 类）; :845 =…`+ pair.confirm`（5 类）; :1193 = `PLAINTEXT_TYPES - setOf("error","ping","pong")`（4 类）；:845 理由"此时还没有可用的 offset"与 :846"`hello.ack.serverTs` 到手时先给初值"自相矛盾 | NR-02（blocker） |
| ADF-07 | high | ✅ 已修 | :557（`ClipboardPush.size: Long`）、:582（`FileEntry.size: Long` ≤4 GiB）、:106（`CLIP_INLINE_MAX` 只约束 `kind=text`）、:918 | — |
| ADF-08 | high | ✅ 已修 | :712（`transfers.sqlite` 崩溃恢复）、:1014（`transferId` 沿用 + 同名同内容提示）、:1452（进程 kill 用例） | — |
| ADF-09 | high | ✅ 已修 | :108（`E4007 E_CHUNK_HASH_MISMATCH`）、:635（`sha256Ok=false` 只重发该块）、:653（28 码含 `E4001–E4008`）、:708（blob 路径 `E4007`） | — |
| ADF-10 | high | ✅ 已修 | :65（权限清单含 `FOREGROUND_SERVICE_CONNECTED_DEVICE`/`POST_NOTIFICATIONS`，明示不申请麦克风）、:66（通知被拒不等于服务停）、:958（`connectedDevice` + `CHANGE_NETWORK_STATE` + 退避 + "不承诺永远在线"）、:962（为何不用 `dataSync`，6h/24h 上限） | — |
| ADF-11 | high | ✅ 已修 | :461（#20 `session.ready` 必发密文、5s/1 次）、:630（`SessionReady(peerSeq)`）、:1071（`online` = 双向 ready + pong）、:1090（`Securing --> Online` 条件） | — |
| ADF-12 | medium | ✅ 已修 | :781（WS 与 blob 共用 per-session nonce 注册表、16384）、:848（"解密前查重、成功后写入"）、:111（容量理由） | — |
| ADF-13 | medium | ⚠️ 部分 | :923（守卫环 128 条/5s）、:929（"为什么 128 而不是 16"）、:1454（10 条/s 用例） | 推导仍写"50 msg/s × 5s = 250 条…取 128…既不误杀"，与 :924"单设备 ≤10 条/秒"矛盾（NR-06） |
| ADF-14 | medium | ⚠️ 部分 | :945（离线队列按已校正 `ts`）、:946（`lastApplied(ts,origin)` 字典序）、:1453（双端同时复制用例） | 同段"相差 <500ms 两条都应用（后者覆盖）"破坏全序，各端"后者"可不同（NR-07） |
| ADF-15 | medium | ❌ 未修 | 连接态机 :1077-1104 已补齐（`Dialing→Reconnecting`、`Handshaking→Idle`、`Discovering→Idle`、`Securing→Reconnecting`、失败边对照表）；传输态机 :1110-1132 **缺 `Offering --> Cancelled`**（只有 :1115 `Accepted --> Cancelled`） | §1.6 :112 声称"补 `Offering/Accepted/Verifying → Cancelled`"——`Verifying→Cancelled` 在 :1126，`Offering→Cancelled` 缺失 |
| ADF-16 | medium | ✅ 已修 | :426（"唯一允许明文的 7 类"，逐项列全）、:115（登记对齐） | — |
| ADF-17 | medium | ✅ 已修 | :885（T7 整条拒绝 `E4008`，不做静默清洗）、:1031（逐段校验规则）、:653（`E4008 E_PATH_INVALID`） | — |
| ADF-18 | medium | ✅ 已修 | :1026（写死 `append → 每 16 块 fsync → .meta.tmp → fsync → ATOMIC_MOVE → fsync(dir)`，并禁止"先更新 offset"）、:1356（§4 复述） | — |
| ADF-19 | medium | ✅ 已修 | :632-639（`FileChunkAck{received, duplicate, sha256Ok, transferId, fileId, code}`）、:454（表行引用数据类） | — |
| ADF-20 | medium | ✅ 已修 | :474（`ErrAction` 六值）、:646（`ErrorBody.action`）、:653（`retryable` 严格布尔）、Frame 已无 `ref` 字段（:398-409） | — |
| ADF-21 | medium | ✅ 已修 | :120（主选 JNA 调 Security.framework）、:858（Keychain 通用密码项实现路径） | API 名两处不一致（NR-16，low） |
| ADF-22 | medium | ✅ 已修 | :387-393（`CLIP_INLINE_MAX=262144` 与 `CLIP_JSON_MAX=327680` 双条件 + `ClipEscapedText` golden vector）、:900（状态机前置条件）、:918、:1195-1196、:1507/:1510（常量表） | — |
| ADF-23 | medium | ❌ 未修 | :716 与 :1294-1295（`v_conn=min` 已写）；但 :1143 `ACCEPTED_VERSIONS=setOf(1)` 与 :1200 `1..1` 两种写法；:1295 说"客户端可解析集合单独定义"而 `Protocol.kt` **未列 `PARSABLE`**；`6.1/6.2/6.3` **无 v1↔v2 双向兼容用例** | 与 §1.6 :122 声称"分两套 + 补双向集成测试"不符 |
| ADF-24 | low | ⚠️ 部分 | ①版本引用已统一 v0.7+sha（:11/:1478）✔；②`5.4`→§5 R4 ✔（:1391）；④`recevier` 已无；⑤:1119 半句已删 ✔；⑥:1123 改 `E5003` ✔ | ③:1391 仍把"macOS 公证"指向 `2.10.3`（实为附录 A D-05）→ NR-15；⑤半句在 :1151 复发 → NR-14 |
| ADF-25 | low | ⚠️ 部分 | :456（#15 `file.finish` 超时"—（单向通知）"、重试 0）、:1118/:1135（"单发，不等应答，无超时"） | **附录 B :1522 仍写"帧超时 … finish 30s"**（同文件内两套口径） |
| ADF-26 | low | ✅ 已修 | :1444（抓包改 `-z follow,tcp,ascii`）、:1450（手机→桌面 100 次采样）、:1451-1458（磁盘满/进程 kill/双端同时复制/三节点/6 位码锁定/nonce 重放 6 类） | 抓包命令参数语法错（NR-17） |
| ADF-27 | low | ✅ 已修 | :952-960（RS-01 §7 七条逐条处置，含"与互联无关"标注）、:1318/:1341（LocalSend 行，Apache-2.0、只借鉴、留 NOTICE）、:30（改为"无 Kotlin 可直接接管的实现"，并解释 Dart/Flutter） | — |
| ADF-28 | low | ✅ 已修 | :82（"47823 起向上回退，47820–47822 不采用"）、:353（只登记）、:1143（`TCP_PORT_RANGE=47823..47829`）、:1458（47823 被占用例） | — |
| ADF-29 | low | ✅ 已修 | :160（JDK 运行时随包分发 + GPLv2+CE 义务）、:196（三项交付：许可副本/源码获取/CI 校验） | — |

**判定汇总**：已修 21（ADF-01/03/04/05/07/08/09/10/11/12/16/17/18/19/20/21/22/26/27/28/29）；部分 5（ADF-02/13/14/24/25）；未修 3（ADF-06/15/23）。

## 3. 三个 blocker 的正确性复核（不看登记表，按原文推导）

### 3.1 ADF-01：4-DH 的 A/B 角色与 `ikm` 顺序是否唯一确定 —— ✅ 成立

| 检查点 | 原文 | 结论 |
| --- | --- | --- |
| 角色定义 | :1210 注释 "A=发起方、B=监听方"；:760 表头 "A（发起方）/B（监听方）" | 唯一 |
| `ikm` 顺序 | :749 `ikm = DH1‖DH2‖DH3‖DH4`，DH1–DH4 在 :750-753 逐个写死为 `ECDH(A_eph,B_eph)`、`ECDH(A_static,B_eph)`、`ECDH(A_eph,B_static)`、`ECDH(A_static,B_static)` | 唯一、且是"绝对角色"而非 my/peer |
| B 侧实现是否会同值 | :762-763：B 行是 `ECDH(B_eph,A_eph)`、`ECDH(B_eph,A_static)`、`ECDH(B_static,A_eph)`、`ECDH(B_static,A_static)`；:765 明确"DH2 用 B 的临时私钥 × A 的静态公钥…**不是**把 A 的两项交换位置" | 同值，且显式警告了最易犯的错 |
| 签名与测试一致 | :1212 `fun sessionKey(role: Role, myStatic: Identity, myEph: Identity, peerStaticPub: ByteArray, peerEphPub: ByteArray, salt: ByteArray): ByteArray`；:1432 `LoopbackHandshakeTest` 双 JVM + 角色互换，断言"两端 `ikm` 相等且 `kSession` 相等" | 与断言一致 |

残余：`role` 与 `ikm` 位置的映射只在注释里（:1210-1211）说明，没有一条单测直接断言"传入 `role=Listener` 时 DH2 用的是 `myEph×peerStatic`"。建议补一条 `SessionKeyRoleMappingTest`（不阻塞）。

### 3.2 ADF-02：`seq` 方向是否三处同口径 —— ✅ 正文同口径，测试断言错

| 位置 | 原文要点 | 同口径？ |
| --- | --- | --- |
| `2.4.2` 帧字段 :405 | "**发送方本地、每方向独立**的递增序号…密文帧必填，明文帧必须为 null" | ✅ |
| `2.4.2` :412 | "接收方只维护**对端方向**的一个高水位（每 `sid` 一份）…两端 `seq` 可以同号…不需 `Frame.from`" | ✅ |
| `2.4.2` 不变量 4 :419 | "设 `seqPeer(sid)` 为本端已收对端帧的最高 `seq`…违反 → `E2005`" | ✅ |
| `2.5.6` :847 | "每条 `sid` 维护 `seqPeer`…收到密文帧 `seq <= seqPeer` → `E2005`" | ✅ |
| `6.2` :1433 | `BidirectionalSeqTest` 双向各 3 帧 "无 `E1003`；再注入乱序/回退帧 → `E1003`" | ❌ 应 `E2005`（NR-03） |

`2.4.2` 三处（:405/:412/:419）+ `2.5.6` 一处（:847）一字不差地同口径，"`E2005`"在三处出现；唯 `6.2` 用例把它写成 `E1003`（`E1003 = E_FRAME_TOO_LARGE`，:656）。→ 缺一个字的修正，但会让实现者以为 seq 违规属于"帧过大"。

### 3.3 ADF-03：`tokenId → pairNonce → kPair → SAS → 双侧确认 → pin` 是否有缺口 —— ⚠️ 有一处真实缺口

| 环节 | 原文 | 缺口 |
| --- | --- | --- |
| ① token 不上线 | :443-444 `pair.request` 携 `tokenId`、注释"不含 token 原文"；:102 `tokenId=SHA-256(token)[0..<16]` | 无 |
| ② 挑战绑定本次连接 | :501 `pairNonce: base64url(32B) 本连接随机`；:521/:819 `proof = HMAC(token, "req\|"+pairNonce+"\|"+deviceId+"\|"+staticPub+"\|"+ephPub)` | 无 |
| ③ `kPair` 派生 | `CryptoBox.pairKey(myStatic, peerStaticPub, token)`（:1215）；桌面侧用 `ECDH(桌面static, 手机static)` | 无 |
| ④ SAS 双侧可见 | :525 `sas`；:522 `sasHint`（仅供预填，真值以 `pair.confirm.sas` 为准）；:831 明确"sas 由 kPair 派生" | 无 |
| ⑤ 双确认与 pin 落地顺序 | :804 用户比对 → "桌面**才允许**落 pin"；:805 桌面回 `pair.confirm`；:806 手机校验 sas → 用户确认 → 手机落 pin；:810 双端各自持久化 | **见下** |

缺口（NR-04）：`pair.confirm` 是**单向**消息（`2.4.4` #5 一次性、无 ack，:445 附近；`2.5.5` 撤销只有"人工移除"），因此存在这条路径：桌面在 :804 落 pin 后发出 `pair.confirm`，手机侧用户点"取消"/`pair.confirm` 解密失败/超时 → **桌面已信任一台手机，手机并不信任桌面**，而文档没有任何"确认超时后撤销 pin"的规则。配对页面"已配对"文案、`trusted=true` 的重连（:807-808）都会出现在半配对状态。实现者只能自行发明回滚，这属于契约漏洞。

## 4. C3 权限清单逐条比对（DOC-00 v0.8 当前文件 :438）

DOC-00 C3 列 11 项；ADR-02 :65 列 9 项并显式排除 2 项。

| DOC-00 C3 项 | ADR-02 是否申请 | 证据 |
| --- | --- | --- |
| `INTERNET` | 是 | :65 |
| `ACCESS_NETWORK_STATE` | 是 | :65、:964 |
| `ACCESS_WIFI_STATE` | 是 | :65、:964 |
| `CHANGE_WIFI_MULTICAST_STATE` | 是 | :65、:964 |
| `CHANGE_NETWORK_STATE` | 是 | :65、:958 |
| `VIBRATE` | 是 | :65 |
| `FOREGROUND_SERVICE` | 是 | :65 |
| `FOREGROUND_SERVICE_CONNECTED_DEVICE`（API 34+） | 是 | :65、:958、:962 |
| `POST_NOTIFICATIONS`（13+，可拒） | 是 | :65、:66、:958 |
| `RECORD_AUDIO` | **否**（属 ADR-01 语音） | :65、:955、:964 |
| `FOREGROUND_SERVICE_MICROPHONE` | **否**（属 ADR-01 语音） | :65、:964 |

结论：**无多、无少**——`互联模块`口径下 9 项 ⊆ C3 的 11 项，且 C3 中 `FOREGROUND_SERVICE_DATA_SYNC` 已被 DOC-00 v0.7 删除（:65 变更记录），与 ADR-02 一致。ADR-02 **明确不申请** `RECORD_AUDIO`/`FOREGROUND_SERVICE_MICROPHONE`（:65、:964 两处），符合任务要求。

一点必须写清的口径（不构成 blocker）：C3 是**app 级**清单，而 ADR-02 只负责互联子集；`AndroidManifest` 的逐条比对必须用 `ADR-01 ∪ ADR-02`，否则 ADR-02 单看会"少 2 项"。建议在 :965 后加一句该口径说明。

## 5. 新增字段与专项核查

### 5.1 `hello.ack.sessionSalt` 的冻结标注与两条降级路径 —— 标注到位，路径有溃口

- 冻结标注：:509 明确"新增的两个字段…冻结前不视为最终"；:1511-1512 常量表同步标"冻结状态见 2.4.5"；OQ-2（:1398）承接。✅
- 两条降级路径的**单条**有效性：
  - 去掉 `sessionSalt` → salt 改 `HKDF-SHA256(ikm="pairNonce‖sessionId", 32)`（:509）。此时 `pairNonce` 仍在，两条通道各自算得出同一 salt，两端 `kSession` 仍逐字节相等。✅
  - 去掉 `pairNonce` → `proof` 前缀 `"req|"` 改绑 `sessionId`（:509）。此时 salt 仍是 `hello.ack.sessionSalt` 的 32B 随机，`kSession` 不受影响。✅
- 溃口：OQ-2 用"**或**"并列两条（:1398），且 :509 的 salt 降级式**依赖 `pairNonce`**。若协议 owner 决定两个字段都不保留，则 `HKDF(salt="pairNonce‖sessionId")` 失去输入，两条路径不可同时成立（NR-10）。必须在 OQ-2 写明"两字段至少保留一个"，或给第三条 salt 源（如 `sid` 派生）。

### 5.2 `pairNonce` 长度是否全文一致 —— 一致（32B），无 16B/32B 混用

| 位置 | 写法 |
| --- | --- |
| :501（字段定义） | `base64url(32B)` |
| :521/:819（`proof` 消息串） | 只引用字段名，无独立长度声明 |
| :1512（常量表） | "32 字节（`hello.ack` 生成，base64url；参与 `proof`…）" |
| :502（`sessionSalt`）/:1511 | `base64url(32B)` / "32 字节" |

全文 `pairNonce` 共 10 处，只有 :501 与 :1512 带长度，均为 32B。✅

### 5.3 端口区间 47823–47829 与 T20 —— 一致

- T20（`docs/00-术语表与全局约定.md:212`）："服务类型 `_erci-link._tcp`，端口 **47823**"；T21（:213）："监听 47823"；D-04（:615）："mDNS（`_erci-link._tcp`，47823）"——上游只钉**主端口 47823**，未钉区间。
- ADR-02：主端口 47823（:1143 `TCP_PORT=47823`），被占时**只向上**回退 47824→47829（:82、:353），`47820–47822` 明确"不采用、仅登记任务书取值"。**不构成对 T20 的违反**（主端口一致，回退是 T20 未规定的空白区，已由 OQ-4 登记）。✅

### 5.4 §5.1 五条 OQ 与正文是否冲突 —— 2 处冲突

| OQ | 与正文 | 判定 |
| --- | --- | --- |
| OQ-1（:1397）Mermaid 未渲染验证 | 与 §1.5 附录 C 声明一致 | 无冲突；**仍未关闭**（本机无渲染器，见 §5.5） |
| OQ-2（:1398）两字段冻结 | 与 :509 的"或"并列 | **冲突**（NR-10） |
| OQ-3（:1399）DOC-00 头部版本行 | DOC-00 头部现写 v0.1、变更记录到 v0.8；OQ-3 仍按"v0.7 变更记录"表述 | 描述已过时，非内容冲突（并入 NR-12） |
| OQ-4（:1400）"47820–47822 文档侧仍可能被误读" | 正文 :82/:353 已写明"不采用、仅登记"，无任何文档侧残留 | **冲突**（NR-11） |
| OQ-5（:1401）SmartScreen 通过率 | 与 §5 风险 R4 / 附录 A D-07 一致 | 无冲突 |

### 5.5 Mermaid 5 图能否渲染 —— 结构合法；本机无渲染器，只能给静态判断

- 5 块头部分别为 `sequenceDiagram`（:789、:979）与 `stateDiagram-v2`（:893、:1077、:1108），合法。
- **stateDiagram 中文标识符风险：实际不存在**——三张状态机的状态名全为 ASCII（`Idle`/`Discovering`/`Dialing`/`Handshaking`/`Pairing`/`Securing`/`Online`/`Degraded`/`Reconnecting`/`Suspended`；`Offering`…`Completed`），中文只出现在冒号后的边标签与 `Note over` 里，Mermaid 接受。
- 但发现两处**语义/显示**缺陷（NR-21）：`:809` 一行写了两条语句 `P->>D: session.ready(密文, kSession) ⇄ D->>P: session.ready(密文, kSession) → 进入 Online`，Mermaid 会把后半段当成消息文本（不报错但只画出一条箭头，"双向"信息丢失）；`:803` 在 `Note over` 里用 `**…**`，Mermaid 不解析 Markdown，会原样显示星号。
- 因此 OQ-1 的"5 图全部可渲染"仍**未被任何人验证**（GitHub/GitLab 预览各点一次未完成）。本报告不作"可渲染"承诺，只承诺语法与结构层面：**无解析级错误、语义有 1 处错**。

## 6. 新发现问题（NR-01…NR-22）

| 编号 | 级别 | 文件:行 | 问题 | 必须修的点 |
| --- | --- | --- | --- | --- |
| NR-01 | **blocker** | `02-桌面端与跨端同步架构.md:612-619`、`:1119`、`:1135`、`:455-457` | `FileProgress` 数据类**没有 `status` 字段**（`:612-619` 只有 `transferId/fileId/received/total/bps/etaSec`），但 `Verifying --> Completed` 的判据是 `file.progress(status=completed)`（`:1119`、`:1135`）；且 `:1135` 说"见 2.4.4 **#16**"，而 #16 是 `file.cancel`（`:457`），`file.progress` 是 **#14**（`:455`）。`ignoreUnknownKeys=false`（`:1268`）下按数据类实现即"永不下发 completed"，按文案实现即"发送未知字段被判 `E1004`"。另：`:1135` 的"60s 内没收到 progress(status=completed) 就判 `Failed(E4001)`"与 `file.finish`（#15、`:456`）"单向通知、发送方自行核对 sha" 是两套完成判据 | 二选一：（a）`FileProgress` 增 `val status: ProgressStatus`（`transferring/verifying/completed/failed`，`@Serializable` 枚举），并同步 `2.4.4` #14 行、`:900` 状态机前置条件、附录 B 常量；(b) 删掉 progress 作为完成信号，`Completed` 只由 `file.finish`（含最终 sha）驱动，`:1135` 改述为"核对 finish 的 sha，不一致 → `RetryingHash`"。无论哪种，把 `:1135` 的 "#16" 改成 "#14"（或改成 "见 2.4.4 #15"） |
| NR-02 | **blocker** | `:421`、`:845-846`、`:1193` | 同一常量 `BOOTSTRAP_TYPES` 三处三种定义：:421 = 4 类（不含 `pair.confirm`）；:845 = 5 类（含 `pair.confirm`），理由"此时还没有可用的 offset"；:1193 = `PLAINTEXT_TYPES - {error,ping,pong}` = 4 类。且 :846 自己说"`hello.ack.serverTs` 到手时先给初值 `serverTs - System.currentTimeMillis()`"，直接否定 :845 的理由 | 保留**一个**定义（`Protocol.kt` 的 `BOOTSTRAP_TYPES`），另两处改为引用；若保留 5 类，删掉 :845 的"没有 offset"理由并改为"`pair.confirm` 的 `ts` 由 `hello.ack.serverTs` 初值校正后判定"；若保留 4 类，则 :845 删 `pair.confirm` |
| NR-03 | high | `:1433` vs `:419`、`:847` | `BidirectionalSeqTest` 断言"注入乱序/回退帧 → `E1003`"，规范（:419 不变量 4、:847）是 `E2005`；`E1003` 是 `E_FRAME_TOO_LARGE`（:656） | 用例两处 `E1003` 改 `E2005` |
| NR-04 | high | `:804-806`、`:1086`、`2.5.5` | pin 双侧落地非原子：桌面在 :804 落 pin 后发单向 `pair.confirm`；手机可能取消/解密失败/超时，文档无"确认超时撤销桌面 pin"规则，产生半配对（桌面 trusted、手机不 trusted） | 定义确认窗口（如 `pair.confirm` 后 120s 内未收到 `session.ready`/首次密文帧则撤销该 `pairId` 的 pin），或把 `pair.confirm` 改为双向（手机回 `pair.confirm.ack`），并在 `2.5.5` 写撤销规则 + 一个"手机取消→桌面 pin 回滚"用例 |
| NR-05 | medium | `:414-424` vs `:1147`、`:1412` | `2.4.2` 列 **9 条**不变量（1–9），但 `2.9.1` :1147 与 `6.2` :1412 都写"`2.4.2` 的 **7** 条不变量" | 三处统一（改 7→9，或把 8/9 并入 1–7） |
| NR-06 | medium | `:923`、`:929` vs `:924` | 守卫环容量推导写"5s 内最多可能写入 **50 msg/s × 5s = 250** 条，取 128…既不误杀"，而 :924 规定"单设备发送速率 **≤10 条/秒**"（5s×10=50，128 绰绰有余）。用 250 论证 128 会得出"误杀"结论，两处速率口径混用（帧速率 vs 剪贴板写入速率） | :923/:929 的 50 msg/s 改为"≤10 条/秒 × 5s = 50 条（余量 2.5 倍）"；或明确区分"帧吞吐 50 msg/s"与"剪贴板写入 ≤10/s"，并说明守卫环只记写入事件 |
| NR-07 | medium | `:946` | 冲突合并先写"仅当 `(ts,origin)` **字典序更大**才应用，否则 `ack(false,E3002)`"，同段末又写"若两条相差 **<500ms**，两条都应用（后者覆盖）"——后者必然违反前者，且"后者"取决于到达顺序，各端可不同，全序键退化为"近同时随机取最后到达" | 删掉 500ms 例外，或改为确定规则："`<500ms` 视为同批，按 `(ts,origin)` 比较后**应用较大者**，并回 `ack(false,E3002)` 给较小者" |
| NR-08 | medium | `:208`、`:212`、`:819`、`:856` | 4 个表格行在代码 span 里出现**未转义的竖线符号**（`:208` `…ErciLink ‖ Measure-Object…`、`:212` `Get-Process ErciLink ‖ Select…`、`:819` `"req‖"+pairNonce…`、`:856` `iv(12)‖ct‖tag`；此处用 ‖ 代替竖线以示形），实测该 4 行的竖线数（6/6/9/10）≠ 表头（5/5/5/6），渲染会破列（`:305` 已正确转义为 `android\|windows`，可作参照） | 4 行内的竖线全部转义为 `\|`（或代码 span 改用 `&#124;`），改完复跑"每行 pipe 数 = 表头 pipe 数"校验 |
| NR-09 | medium | `docs/00-术语表与全局约定.md:406` vs `02-…:1427`、`:1442-1458` | DOC-00 M4 验收 3 项中，"**配对成功率 ≥95%**"与"**配对后重启仍保持信任**"在 ADR-02 §6 无任何用例（`PairFlowTest`（:1427）只断言 pin 落库 + 当次 `trusted=true`；6.3 表 :1442-1458 有冷启动/P95/1GB/抓包/未配对，无"重启后仍 trusted"与成功率统计） | 6.3 增两行：①"连续配对 40 次（含 10 次故意错码/取消）→ 成功率 ≥95%"；②"配对成功后重启两端 → `trusted=true`、免配对直连（F1 已要求，:36）" |
| NR-10 | medium | `:509` vs `:1398` | OQ-2 用"或"并列两条降级，而 salt 的降级式 `HKDF(ikm="pairNonce‖sessionId")` 依赖 `pairNonce`；两字段同时被否则该式无输入，"两端 `kSession` 逐字节相等"的保证失效 | OQ-2 改为"**至少保留 `pairNonce`**；若两字段都不保留，salt 改由 `sid` 派生（`HKDF(ikm="sid‖…")`）"，并在 :509 补这第三条 |
| NR-11 | medium | `:1400` vs `:82`、`:353` | OQ-4 称"47820–47822 **文档侧仍可能被误读**"，但正文已两处写明"不采用、仅登记"，文档侧无残留；OQ-4 的现状描述与正文不符 | 改写 OQ-4 现状为"任务书 T20 未写区间，ADR-02 已只向上回退；DOC-00 侧无需改动"，或直接关闭该 OQ |
| NR-12 | medium | `02-…:11`、`:1478` vs `docs/00-…`（当前 60,241B/629 行/sha `f96677…`，变更记录 v0.8） | ADR-02 以 `v0.7 + sha 9C8D729A…` 双锚定 DOC-00，但仓库当前 DOC-00 已是 **v0.8**（60,241B/629 行/sha `f96677…`），锚点已漂移；OQ-3 的表述（"头部与 v0.7 变更记录不一致"）也已过时（头部 v0.1 vs 变更记录 v0.8） | 更新 :11/:1478 的版本与 sha 为当前 v0.8（或在 OQ-3 注明"锚定 v0.7，待 v0.8 复核后同步"）；同步 OQ-3 措辞 |
| NR-13 | low | `:130` | 整改统计自相矛盾："新增错误码 3 条（E2007/E4007/E4008）、**合并 1 条（原 E2008 并入 E2003）**"，则 23+3−1=25；但同段与 :91/:653 都说总数 **28**（= 25+3）。且 **`E2008` 全文不存在**（v1.0 也没有），"合并"无对象 | 删掉"合并 1 条"或改为真实变更说明；总数按 :653 的 28 为准并对齐算式 |
| NR-14 | low | `:1151` | `PeerClient.kt / PeerServer.kt` 行仍是自问自答半句："只依赖 Ktor **接口**？不：见下方"传输抽象""——ADF-24 只清了 :1119 的那处，此处复发 | 改为陈述句"只依赖 Ktor **接口**（见下方"传输抽象"）" |
| NR-15 | low | `:1391` | "其余（如 macOS 公证成本…）已在 **2.1.2/2.10.3** 与 4.2 内处理"，而 2.10.3 是"版本不匹配的用户可见行为"（:1299），公证只在 2.1.2 与附录 A D-05（:1489） | 改指"2.1.2 与 附录 A D-05" |
| NR-16 | low | `:858` vs `:120`、`:121` | :120/:121 写 `SecItemAdd/SecItemCopyMatching`（现代 API），:858 写 `SecKeychainAddGenericPassword`/`SecKeychain…`（已弃用 API）；实现者会按不同 API 落地 | 统一为 `SecItem*`（`SecItemAdd`/`SecItemCopyMatching` 配 `kSecClassGenericPassword`） |
| NR-17 | low | `:1444` | `tshark -i Wi-Fi -f "tcp port 47823" -z follow,tcp,ascii=0`：`-z` 的 follow 语法是 `follow,tcp,ascii,<stream>`，用 `=` 会被拒绝 | 改为 `-z follow,tcp,ascii,0` |
| NR-18 | low | `:1233`、`:1250-1254`、`:1161`、`:1238` | `2.9` 契约引用了 4 个**全文无定义**的类型：`PairDecision`（:1233）、`ClipPayload`（:1250/1251/1254）、`BlobResponse`（:1161）、`ConnState`（:1238 "2.8.2 的枚举"但 2.8.2 无 `@Serializable enum`） | 在 `2.9.2` 补这 4 个类型定义（或注明"平台层类型，见 2.9.3 接口说明"） |
| NR-19 | low | `:525` vs `:423` | :423 "`pair.confirm` 为 `kPair`（**唯一例外**）"，:525 注释"`keyResolver` 的**唯二例外**"——数字不一致（若指 `pair.confirm` + blob 则 :423 漏写） | 统一为"唯一例外"，或在 :423 补第二个例外并说明 |
| NR-20 | low | `:945` | 离线队列"溢出丢最旧并记一条 `E5002` 计数"，而 `E5002 = E_BUSY`（:683 "收包速率 >50 msg/s 或线程池饱和"）——本地队列溢出与"对端灌包"是两回事，计数会误导排障 | 改为本地指标（如 `queue_overflow_total`）或新增专用码；至少注明"仅计数，不作为错误帧回对端" |
| NR-21 | low | `:809`、`:803` | Mermaid 语义缺陷：`:809` 一行两条语句（`P->>D: … ⇄ D->>P: …`）只画一条箭头；`:803` `Note over` 里的 `**…**` 会原样显示星号 | `:809` 拆成两行 `P->>D:` 与 `D->>P:`；`:803` 去掉 Markdown 加粗 |
| NR-22 | low | `:94`、`:1393` | ①`:94` §1.6 标题写"v1.0 → v1.1 整改登记"，而文档已是 v1.2（:8），v1.1→v1.2 的改动无登记小节；②`#### 5.1 开放问题` 挂在 `## 5` 下，层级跳跃（### 才正确） | 标题改"v1.0 → v1.1 → v1.2 整改登记"并补 v1.2 行；`:1393` 改 `### 5.1` |

## 7. 回归检查（第一轮已修项的"改坏"排查）

| 检查项 | 结果 | 证据 |
| --- | --- | --- |
| 章节编号连续 | ✅（1.1–1.6；2.0–2.10.3；3；4.1–4.3；5；6.1–6.4；7；附录 A–C） | 全量标题扫描 |
| 标题层级 | ⚠️ 1 处跳跃 | `:1393` `#### 5.1`（NR-22） |
| 表格列数与分隔行一致 | ❌ 4 行破损 | `:208`/`:212`/`:819`/`:856`（NR-08）；`:305` 已正确转义 |
| 代码围栏成对 | ✅ 36 个 = 18 对 | 全量计数 |
| 禁用词（待定/TODO/TBD） | ✅ 0 命中 | 全量 grep |
| "变更请求" | ✅ 仅否定语境 | `:964` "已接受（不再是"变更请求"）" |
| 旧 DOC-00 锚点（8316c482 / CDE993B7 / v0.1 / v0.3） | ✅ ADR-02 内 0 命中 | 全量 grep（`v0.1` 仅出现在 DOC-00 自身头部 :7，非 ADR-02 引用） |
| GPL 表述（不得出现"复制 GPL 代码"） | ✅ | `:30`、`:1318`、`:1341`：LocalSend Apache-2.0 只借鉴机制、复用须留 NOTICE；`:1344` GPL/LGPL/AGPL/SSPL 一律不引入 |
| 错误码集合 | ✅ 28 条自洽（:653 = E1001–1007/2001–2007/3001–3003/4001–4008/5001–5003） | 除 NR-13 的统计句 |

## 8. 必须修的 blocker 清单（判 pass 的最小集）

1. **NR-01**（blocker）：`FileProgress` 补 `status`（或改由 `file.finish` 承载完成判定）+ 修正 `:1135` 的 "#16" → "#14"（或 "#15"），并让 `2.4.4` #14 行、`:900`、附录 B 三处一致。
2. **NR-02**（blocker）：`BOOTSTRAP_TYPES` 收敛为单一定义（含/不含 `pair.confirm` 二选一），删掉 `:845` 与 `:846` 互相否定的理由。**此项与 ADF-06 未闭环是同一处，修一次即可同时闭环 ADF-06。**
3. **ADF-15 未闭环**：补 `Offering --> Cancelled`（`2.8.3` :1110-1115 之间），使"用户拒绝/超时前取消"有边。
4. **ADF-23 未闭环**：定义 `PARSABLE_VERSIONS`，统一 `:1143` 与 `:1200` 的写法，并在 `6.2/6.3` 补 v1 client↔v2 server / v2 client↔v1 server 两个用例。
5. **ADF-25 未闭环**：删 `附录 B :1522` 的"finish 30s"（与 `:456`/`:1135` 的单向通知冲突）。
6. **NR-04**（high，但属"配对信任"关键路径）：给出 `pair.confirm` 后未完成会话时的 pin 回滚规则（或改双向确认）。

判 pass 还需（非 blocker 但必须一并清掉，否则复审会退回）：NR-03（测试错误码）、NR-05（7/9 条不变量）、NR-06/NR-07（两处语义矛盾）、NR-08（4 行表格转义，属"回归检查"硬项）、NR-09（M4 两项验收无覆盖）、NR-10/NR-11（OQ-2/OQ-4 与正文冲突）、NR-12（DOC-00 锚点）。

## 9. 复核方法与残余不确定性

- 方法：`read`/逐行定位原文（不用 §1.6 登记表作证据）；脚本统计围栏/标题/表格 pipe 数；黑白名单 grep（旧 sha、禁用词、错误码、`pairNonce` 长度、权限名）；对 ADF-01/02/03 做人工推导复核；对 5 张 Mermaid 做静态语法判断。
- **未做**：Mermaid 真实渲染（本机无渲染器，OQ-1 仍开放，只能给"无解析级错误 + 1 处语义错"的静态结论）；未运行任何构建/测试（本 ADR 尚无代码）。
- 不确定性 1：DOC-00 在评审期间由 v0.7 推进到 v0.8，§4 的 C3 比对基于**当前 v0.8 文本**；v0.8 变更记录未提 C3，故按"v0.7→v0.8 未动 C3"处理。若实际改动过 C3 而未登记，§4 需重跑（NR-12 也要求重锚）。
- 不确定性 2：`:819` 与 `:856` 的表格破损可能是编辑器自动格式化引入，但不是"显示问题"——GitHub/VS Code 渲染确实会破列，属文档缺陷。
- 本报告与第一轮 findings 的差异：第一轮 3 条 blocker 我全部复核为**已修**（ADF-01/02/03 正文层面），新 blocker 来自整改**引入**的一致性缺口（NR-01）与**未真正落地**的 ADF-06（NR-02），不是第一轮结论被推翻。
