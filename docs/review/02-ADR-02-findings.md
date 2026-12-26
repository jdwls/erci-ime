# ADR-02 评审 findings（桌面端与跨端同步架构）

| 项 | 值 |
| --- | --- |
| 评审对象 | `docs/adr/02-桌面端与跨端同步架构.md`（1317 行 / 109,916 B，sha256 `14E583C6F52D039D652E871EE5EB85F0341E7DE60F4D165E2EB5BDED38D4CC29`） |
| 契约基线 | `docs/00-术语表与全局约定.md` v0.3（sha256 `CDE993B7EC91B1DC1CF184BC49EFACF6762B4586CE76CB2168368B525D226861`，实测一致） |
| 选型依据 | `docs/research/01-技术选型验证.md` v1（§5 跨端机制、§6 桌面栈、§7 Android 限制、§9 问题 4/5） |
| 需求依据 | 用户 10 条需求第 2、9、10 条 +「模仿小米互联服务」（由 DOC-00 §1.4 / T21 承接） |
| 评审员 | rev-desktop（独立评审，未参与撰写；未修改 ADR-02 / DOC-00 / 未写业务代码） |
| 日期 | 2026-12-13 |
| 评审范围 | 契约一致性、协议可实现性、安全、状态机、文件传输、性能与测试、文档质量 |

## 结论

**needs_revision**。

ADR-02 的架构方向、契约对齐与文档完备度总体扎实：19 类消息、字段级 schema、25 条错误码、密钥体系、三条发现路径、断点续传与验证矩阵都已落到可实现的粒度，DOC-00 的 T17/T20/T21/T22/T23/T34/T40、C1/C3/C8/C9/C10、D-04/D-05/D-07 均有明确落点。但存在 **3 个 blocker** 与 **8 个 high**：4-DH 组合顺序按“my/peer”相对描述会导致双端会话密钥不一致；`seq` 未定义方向，同 `sid` 双向发送会互相判重放；配对 `token` 明文且 `proof` 不绑定服务端挑战，抓包后可自选密钥劫持配对。这三项不修，M4 的配对、加密会话与双向剪贴板无法按文档实现，故不能判 pass；问题均可在本 ADR 内收敛，无需推翻架构，故不判 reject。

**位置列缩写**（下文均按“文件:行号”引用）：
- `ADR-02` = `docs/adr/02-桌面端与跨端同步架构.md`
- `DOC-00` = `docs/00-术语表与全局约定.md`
- `RS-01` = `docs/research/01-技术选型验证.md`

## Findings

| ID | severity | 位置 | 问题 | 必须修的点 | 依据条款 |
| --- | --- | --- | --- | --- | --- |
| ADF-01 | **blocker** | ADR-02:642-652、:654、:687 | 4-DH 的 `ikm = DH1‖DH2‖DH3‖DH4` 用“my/peer”相对描述：`DH2 = ECDH(myStatic, peerEph)`、`DH3 = ECDH(myEph, peerStatic)`。发起方与监听方各自代入“my”后，DH2 与 DH3 两个 32B 块在拼接序列中互换，HKDF 输入不同，两端 `kSession` 不同，首帧 AEAD 必失败。这不是实现细节，是握手必失败。 | 在 2.5.2 写死角色：A=发起方（TCP connect 方）、B=监听方；`DH2 = ECDH(A_static, B_eph)`、`DH3 = ECDH(A_eph, B_static)`、`DH4 = ECDH(A_static, B_static)`；两端都按 A/B 角色拼 `ikm`，禁止按 my/peer；`hello` 显式携带角色或在 `hello.ack` 回 `role`；补双 JVM loopback 断言两端 `kSession` 逐字节相等。 | 2.4.2 不变量 3、2.5.2、2.5.4；T34；6.2 `PairFlowTest` |
| ADF-02 | **blocker** | ADR-02:345、:358、:721 | `seq` 定义为“会话内单调递增，从 1 开始”，但同一 `sid` 的双向帧由两端发送（`clipboard.push ⇄`、`file.* ⇄`、`ping ⇄`），`Frame` 没有方向/发送方字段；2.5.6 只维护“每 sid 一个 seq 水位”。两端各自从 1 计数时，对方首个密文帧 `seq=1` 必不大于已建立水位，按 2.4.2 第 4 条与 721 行判 `E2005`，双向会话在第一次反向发送时断。 | 明确 `seq` 是“发送方本地、每方向独立”的计数器；接收端按 `(sid, 发送方角色)` 维护两个水位（或 `Frame` 增 `from`）；改写 2.4.2 第 4 条与 2.5.6 为“只校验对端方向的 seq”；补交错了双向加密帧的单测（A→B、B→A 各 3 帧）。 | 2.4.2 不变量 4、2.5.6、2.4.4 方向表 |
| ADF-03 | **blocker** | ADR-02:379、:438-447、:684-707 | `pair.request` 是明文帧且直接携带 `token` 原文；`proof = HMAC(token, 把 "req"、deviceId、staticPub 用半角竖线拼接)` 不含服务端挑战、不绑定本次 TCP 连接的 `ephPub/sid`。同网段攻击者抓到一次 `pair.request` 后，可用同一 token、自选 `staticPub` 重放（`proof` 可自行重算），桌面端按 2.5.4 校验 token+proof 通过，用 `kPair = ECDH(桌面static, 攻击者static)` 回 `pair.confirm`；攻击者有自己私钥可解出 confirm，桌面端随后落 pin，攻击者成为受信设备。705-707 行“即使 token 被旁路泄漏，攻击者也算不出 kPair”只在“原样重放原手机 staticPub”时成立，对“自选密钥”不成立。 | ①`pair.request` 不再发 token 原文，改发 `tokenId = SHA-256(token)[0..8]`；②`hello.ack` 增 `pairNonce`（32B 随机、绑定该连接），`proof = HMAC(token, 把 "req"、pairNonce、deviceId、staticPub、ephPub 用半角竖线拼接)`；③`pair.confirm` 增双方 `fingerprint` 与 `SAS = HKDF(kPair,"sas")[0..6]`，桌面端显示 6 位确认码，用户在手机端比对后点确认才落 pin；④重写 705-707 的论证，承认“token 泄漏 + 自选密钥可劫持”，把 SAS/用户确认列为必要缓解。 | 2.5.4、2.5.9 T2、T19、T40、C3 |
| ADF-04 | **high** | ADR-02:709、:696-699、:573 | 6 位互联码路径使用同一 `proof = HMAC(token, …)`。token 空间仅 10^6，抓到一次 `pair.request` 即可离线穷举 token（10^6 次 HMAC，秒级），再以自选 `staticPub` 重放完成配对；在线限速写“对该 deviceId 的失败计数做全局限速”，但 `deviceId` 由 `hello` 自报、未认证，攻击者每次换 `deviceId` 即可绕过 5 次/10 分钟；573 行“5 次后锁 10 分钟”与该机制重复且未说明计数键。 | 6 位码路径改 PAKE（SPAKE2/OPAQUE 类），或把 6 位码降级为“带外 SAS 确认”、真正校验用二维码 160-bit token；限速键改为 `(源 IP, tokenId)` 或 `(源 IP, 桌面实例)`，不按自报 deviceId；锁定计数在服务端内存、跨连接保留；若首版不做 PAKE，必须在 1.3/2.5.4 明示“6 位码仅便捷通道，安全强度低于二维码”，UI 默认引导二维码；补“换 deviceId 仍被锁”的测试。 | T40（300s/5 次）、2.5.4、2.5.9 T4 |
| ADF-05 | **high** | ADR-02:363、:380、:449-456、:686 | `pair.confirm` 不在 `PLAINTEXT_TYPES`，按 2.4.2 不变量 2/3 必须 `ct != null` 且 `sid/seq/nonce != null`，codec 会按会话密钥 `kSession` 解密；但此刻 4-DH 尚未执行、`kSession` 不存在，实际用的是 `kPair`。文档未规定 codec 如何在 `pair.confirm` 上切换密钥、是否豁免不变量 3、`sid` 从何而来（`hello.ack.sessionId` 可用但 `seq` 无来源）。照不变量实现会先被判 `E_NOT_SECURED`/`E1007`，配对无法完成。另 363 行写“唯一允许明文的 5 类”，同句实际列 7 类（hello、hello.ack、pair.request、pair.reject、error、ping、pong）。 | 在 2.4.2/2.5.4 增“密钥选择例外”：`pair.confirm` 允许在 `kSession` 就绪前发送，`ct` 用 `kPair` 解密；明确其 `sid` 取 `hello.ack.sessionId`、`seq` 为该连接首个密文序号（或规定免 seq 但保留 nonce）；`ProtocolCodec.decodeFrame` 增 `keyResolver(type)`；`PLAINTEXT_TYPES` 改为 7 类常量，单测断言集合大小；补 `pair.confirm` 正/负 golden vector。 | 2.4.2 不变量 2/3、2.4.5、2.5.4、6.1 |
| ADF-06 | **high** | ADR-02:360、:719-720、:1239-1243 | ①`ts` 窗口对每一帧生效，但首个 `hello` 的 `ts` 是发送端未校正的本地时间，此时还没收到 `hello.ack.serverTs`；两端时钟差 >30s（6.3 用 Set-Date 前进 5 分钟验证）时，`hello` 先被判 `E2005`，校正永远没有机会执行，与 720 行“相差几分钟也能工作”及 1243 行用例直接矛盾。②校正模型是“本端全局一个 offset”，但全互联 N 台设备时钟不同、每个会话监听方不同；对 A 校正后的 `ts` 对 B 就是错的，28 条会话无法共用同一 offset。③720 行公式 `((t1-t0)+(t2-t3))/2` 的 t1/t2/t3 未定义，`Pong` 只带 `ts/uptimeMs`，拿不到四个时间戳。 | ①`hello`/`hello.ack`/`pair.*` 不做 ±30s 校验（或首帧允许 ±10 分钟），`hello.ack` 后再启用窗口；②offset 改为 `Session.clockOffset`（每 peer/会话一份），`ping/pong` 只修正本会话；③定义 `offset = peerTs - (tSend+tRecv)/2`，`Pong` 增 `t2/t3` 或明确只用 `ts`；④6.3 增加三机不同偏移（+5min/0/-3min）联调。 | 2.4.2 不变量 6、2.5.6、6.3、M4 |
| ADF-07 | **high** | ADR-02:477、:502、:1204 | `ClipboardPush.size: Int` 注释称“kind=file_ref 时为文件 size（Long→Int 前须校验 ≤4GB）”，但 Int 上限 2,147,483,647（≈2GiB），T22 允许单文件 4GiB；2GiB–4GiB 的文件引用无法表达。R5 的缓解“`ClipboardPush.size` 是 Int → require(size<=2GiB) 并改走 `file_ref`”是循环：`file_ref` 本身就是 `ClipboardPush`，改走它仍要带 size，且 2.6.1/2.7.1 已规定 >256KB 就走 `file_ref`。 | `ClipboardPush.size` 改 `Long`；或 `kind=file_ref` 时不带 size，由 `FileEntry.size: Long` 提供；`CLIP_INLINE_MAX` 仅约束 `kind=text`；2.6.2/2.7.2/R5 同步；补 2GiB/3GiB/4GiB 边界单测。 | T22（4GB）、T23、2.6.2、R5 |
| ADF-08 | **high** | ADR-02:872-878、:1171 | 续传权威是接收方持久化的 `receivedOffset` + `.erci.meta`；但续传还要求发送方“重连后重新 `file.offer` 沿用原 `transferId`”。`TransferManager` 任务表只在内存（2.2.1），发送方进程重启/断电后 transferId 丢失；若重新生成 transferId，接收方按 878 行把旧 `.part` 改名 `name.part.old`，offset 归零，T23 的“断电续传”退化为全量重传。4.1 行 1171 声称“崩溃/断电后仍能对齐”只覆盖接收端崩溃，未覆盖发送端。 | 在 `HistoryStore`/Room 增“出站传输清单”（transferId、fileId、size、sha256、目标、accepted offsets），启动时恢复任务；或新增接收方发起的 `file.resume`（带 transferId 与 `.meta` 摘要，需新增消息类型并更新 19→20）；若 transferId 不一致但 size/sha256 相同，桌面端提示“沿用旧任务”而不是直接改名；把 4.1/6.1 表述改为“接收端崩溃可续，发送端重启依赖出站清单”。 | T23、2.7.2、2.7.3、4.1、M4 |
| ADF-09 | **high** | ADR-02:580、:608、:611、:871 | `E4001` 同时用于“整文件 SHA-256 不一致”（2.4.6：删除 `.part`、回 `file.finish`、发送方 offset=0 重传）和“分块明文 SHA-256 与 `X-Erci-Sha256` 不一致”（2.4.7：400/E4001、不落盘）。后者若按 E4001 语义删 `.part`，整个文件作废，与 611 行“同 offset 重发，最多 3 次”直接冲突，实现者无法同时满足。 | 新增 `E4007 E_CHUNK_HASH_MISMATCH`（HTTP 400、retryable=true、同 offset 重试、不删 `.part`、不推进 offset）；`E4001` 仅保留给 `file.finish` 的整文件不一致；2.4.6/2.4.7/2.7.2/6.1 的用例与断言同步；补“坏块重发 3 次后整文件仍成功”的测试。 | T22、2.4.6、2.4.7、2.7.2 |
| ADF-10 | **high** | ADR-02:65、:827、:903、:1112；DOC-00:438、:71 | 手机端写“前台服务（FOREGROUND_SERVICE，C3 允许）+ 常驻通知”，但 DOC-00 C3 只列 INTERNET/VIBRATE/FOREGROUND_SERVICE，`targetSdk=35`。Android 14+ 启动 FGS 必须声明 type（否则 MissingForegroundServiceTypeException）；`dataSync` 需 `FOREGROUND_SERVICE_DATA_SYNC`，且 Android 15 对 `dataSync` 有 6 小时/24 小时上限，不能支撑“常驻”；常驻通知在 Android 13+ 需 `POST_NOTIFICATIONS` 运行时权限（C3 未列），被拒后通知不显示。ADR 未给 FGS type、未给权限清单、未给 Android 15 降级，2.6.6 的“保活”承诺不可实现。 | 明确 FGS type = `connectedDevice`（配 `FOREGROUND_SERVICE_CONNECTED_DEVICE` + `CHANGE_NETWORK_STATE` 普通权限），或 `dataSync` + 明示 6h/24h 上限与到点降级；补 `POST_NOTIFICATIONS` 请求与拒绝后的 UI（无通知但服务运行）；向 DOC-00 C3 提变更（新增上述权限）并在 LG-00/权限表登记；2.6.6/2.10.1 同步“常驻≠永久在线”。 | DOC-00 C3:438、targetSdk 35:71；RS-01 §7 第 5 条；T21 |
| ADF-11 | **high** | ADR-02:949、:933-935、:393-394 | `Securing --> Online` 的条件是“4-DH 就绪且首帧密文校验通过”，但协议没有任何“会话建立后必发”的密文帧：`ping/pong` 是明文，`clipboard.push/file.offer` 只在用户操作时发；空闲连接永远停在 `Securing`，2.8.1 的 `online` 判据却是“2 次心跳内收到 pong”（明文，可在 Securing 阶段收到）。同一“在线”概念有两套互斥判据，UI 绿点与心跳超时无法一致实现。 | 增必发密文控制帧 `session.ready`（双向各一次，AEAD(kSession)，带 sid/seq），`Securing → Online` 改为“收到对端 `session.ready` 且本地已发出”；消息总表 19→20 类，`PLAINTEXT_TYPES` 不含它；2.8.1 的 online 改为“session.ready 完成 + pong 正常”；补“空闲 60s 仍进入 Online”的状态测试。 | 2.8.2、2.8.1、2.4.4、M4 |
| ADF-12 | **medium** | ADR-02:666、:721、:587 | 2.5.6 的 nonce 缓存只描述“每 sid 维护”，2.4.7 的 blob 解密路径未要求把 body 里的 12B nonce 加入同一集合；WS 帧与 blob 共用 `kSession`，跨通道或跨 blob 的 nonce 重复不会触发 `E2004`，与 666 行“同 sid 内出现重复 nonce 直接 E2004”的承诺不符。容量 4096/300s 也小于 587 行允许的 50 msg/s × 300s = 15000，`id` 幂等窗口实际只有约 82s。 | 定义 per-session 统一 nonce 注册表，WS 帧与 blob 都在解密前检查并写入；容量按峰值设 16384（或 nonce 30s/4096、id 300s/16384 分档）；在 2.5.6 写明“id 缓存覆盖时长 = 容量/峰值速率”，并把 50 msg/s 与容量做一致性单测。 | 2.5.3 nonce 唯一性、2.5.6、2.4.7、E2004/E5002 |
| ADF-13 | **medium** | ADR-02:795、:798-804 | 守卫环 16 条/5s，但 2.6.2 允许单设备 10 条/秒发送、2.4.6 允许 50 msg/s 接收；5s × 10 = 50 条，16 条环在 1.6s 内即被覆盖，5s TTL 名存实亡。Windows 剪贴板通知滞后 1–2s 时，恰好需要覆盖 10–100 条写入，16 条不足以防“自己写自己”的回环。 | 守卫环容量改 64（或按 5s × 峰值 50/s = 256，内存可接受则 128）；TTL 仍 5s；写入速率上限与容量在同一表里给出推导；补“10 条/s 连续 3s + 200ms 轮询”与“50 msg/s 压测”两个用例，断言不产生回环。 | 2.6.2、2.6.3、T17 |
| ADF-14 | **medium** | ADR-02:480、:818 | 冲突合并“以 `copiedAt` 晚者为准”，但 `copiedAt` 是“复制发生的本机毫秒”，2.5.6 只校正 `ts`，不校正 `copiedAt`；两端时钟差 5 分钟时，慢钟设备的复制永远输。全互联 fan-out 下，若某条在离线队列溢出（32 条/10 分钟）时丢失，各端看到的“最大 copiedAt”不同，三节点可收敛到不同内容；文档未定义全序或“允许分叉”的验收口径。 | 用已校正的帧 `ts`（或 `(ts, origin)` 字典序）作为全序键，本端维护 `lastApplied(ts,origin)`，仅当新键更大才应用；`copiedAt` 只用于 UI 展示；明确“队列丢条目时分叉为可接受”并给 UI 提示；补三节点同时复制（≤500ms 与 5min 偏移两种）测试。 | 2.6.5、2.5.6、2.6.4、T17 |
| ADF-15 | **medium** | ADR-02:939-960、:962-985 | 连接态机缺失败边：`Dialing` 只有“TCP 建连→Handshaking”，无 connect 超时/拒绝→`Reconnecting`；`Handshaking` 只有 `trusted=false/true` 两条，无 hello 超时、`E1001`、用户取消→`Idle`；`Discovering` 无“暂停/无网/退出”出口；`Securing` 无密钥/首帧失败出口。传输态机缺 `Offering/Accepted/Verifying → Cancelled`，`RetryingHash` 无“多次不一致→Failed”。按现状无法为每个状态写穷尽分支，实现会出现悬挂状态。 | 补 `Dialing → Reconnecting`（connect 失败/2s 超时）、`Handshaking → Idle`（hello 5s 超时/E1001/用户取消）、`Discovering → Idle`（暂停/无网/退出）、`Securing → Reconnecting`（E2004/密钥失败）、`Offering/Accepted/Verifying → Cancelled`、`RetryingHash → Failed`（N=3）；每条边标事件与错误码；用状态覆盖测试断言无悬挂。 | 2.8.2、2.8.3、2.4.4 |
| ADF-16 | **medium** | ADR-02:363 | `PLAINTEXT_TYPES` 写“唯一允许明文的 5 类”，同句列出 7 个类型（hello、hello.ack、pair.request、pair.reject、error、ping、pong）。codec 常量若按“5 类”实现会漏 error/ping/pong 或 pair.reject，导致合法帧被判 `E1007`。 | 改为“7 类”，在 2.9.1 `Protocol.kt` 中定义为 `setOf(...)` 并在单测断言 `size == 7` 且与 2.4.4 表一致；补每个明文类型的 golden vector。 | 2.4.2、2.9.1、6.1 |
| ADF-17 | **medium** | ADR-02:757、:583、:511、:918 | `E4004 E_TRANSFER_GONE` 被三处复用：①`file.accept`/`expiresAt` 过期（511、918）；②`relPath` 含 `..`/绝对路径/非法字符（757）；③T7 说“一律拒绝”，2.7.4 说“非法字符替换为 `_` 并在 UI 提示”，两套策略冲突。同一错误码三种语义，调用方无法区分“重发 offer”与“文件名问题”。 | 新增 `E4008 E_PATH_INVALID`（或 `E1004`）专用于文件名/relPath 非法；明确策略：桌面端“清洗+提示”还是“拒绝”；`E4004` 仅保留 transfer 不存在/过期；2.4.6/2.5.9/2.7.4 同步。 | 2.4.6、2.5.9 T7、2.7.4 |
| ADF-18 | **medium** | ADR-02:608、:872、:888 | 只写“追加写 `.part` + fsync（每 16 块或 16MB）”，未规定 `receivedOffset`/`.meta` 的持久化顺序与原子性。若先更新 `.meta` 后 fsync 数据，断电后 `.meta` 领先于已落盘字节，续传从领先 offset 开始，中间缺块，最终整文件 SHA-256 必失败（E4001），1GB 传输全量重传；若先 fsync 后写 meta 则安全但文档没说。`.meta` 本身是否原子替换也未写。 | 写死顺序：append → 每 16 块 `fsync(.part)` → 临时文件写 `.meta` + `Files.move(ATOMIC_MOVE)` + `fsync(dir)` → 更新内存 offset；resume 以 `.meta` 为准并把 `.part` `truncate(meta.received)`；补“kill -9 在 fsync 前/后”两个断电注入测试。 | T23、2.7.2、2.7.3、4.1 |
| ADF-19 | **medium** | ADR-02:388-390、:590、:609、:853 | `file.chunk.ack` 在 2.4.4 表与 2.4.7/2.7.1 中出现，但 2.4.5 没有对应 `@Serializable` 数据类；200 响应体有三种写法：`{received, sha256Ok}`（2.7.1）、`{received, duplicate:true}`（609）、笼统“FileChunkAck 的 JSON”（590）。生成代码时无类型可依，golden vector 无法覆盖。 | 定义 `@Serializable data class FileChunkAck(val received: Long, val duplicate: Boolean = false, val sha256Ok: Boolean = true)`；409 响应定义为 `{received, code:E4002}`；`X-Erci-Sha256` 缺失/格式错给 `E1004`；2.4.4/2.4.7/2.7.1 统一引用该类。 | 2.4.5、2.4.7、2.7.2、T22 |
| ADF-20 | **medium** | ADR-02:555、:562-588 | `ErrorBody.retryable: Boolean` 是布尔，但错误码表有 4 个非布尔值：1005“⚠️ 重建”、2005“⚠️ 重连”、5001“⚠️”、5003“⚠️”；另有 2002/2003“✅ 换码”、3001“✅ 转通道”、4001“✅ 重传该文件”、4002“✅ 对齐”、4003“✅ 清理后”、4005“✅ 稍后”，语义都不是“原请求可重试”。`ErrorBody.ref` 与 `Frame.ref` 重复，未规定哪个优先。 | retryable 列全部改 `true/false`；新增 `action` 枚举（retry、reconnect、re_pair、switch_channel、clean_then_retry、none）或给固定映射表；删 `Frame.ref` 或规定“ErrorBody.ref 优先、Frame.ref 仅用于非 error 帧”；补每个码的序列化用例。 | 2.4.5、2.4.6、2.4.2 |
| ADF-21 | **medium** | ADR-02:730 | macOS 用 `security add-generic-password -U -w <b64>` 把密钥明文放在 argv；同机同用户进程可通过 `ps` 读到，直接破坏 2.5.7“落盘永远是密文、日志不打印密钥”和 T8 的“本地恶意进程”防护；命令失败时错误输出也可能带密文。 | 改为 `security add-generic-password -w` 交互式/stdin 写入（不把明文放 argv），或 JNA 调 Security.framework；若保留 CLI，在 T8 残余风险登记“argv 可见”，并在 LG-00 记录调用方式；禁止把命令与密文拼进日志。 | 2.5.7、2.5.9 T8、C9 |
| ADF-22 | **medium** | ADR-02:790、:333、:566 | 内联上限按“text 的 UTF-8 字节数 ≤262144”计，但 WS 帧装的是 `ct` 的 base64url（+4/3）与 JSON 转义；262144 字节若含引号/反斜杠（每个转义为 2 字节）或 C0 控制字符（`\u00XX` 6 字节），JSON 可膨胀 2–6 倍，base64 后达 0.7–2.1MB，超 `MAX_WS_FRAME=512KB`，触发 `E1003` 而不是走 `file_ref`。2.6.2 的“留 2 倍余量”不成立。 | 阈值改为“JSON 编码后的 text 字段 ≤393216 字节”（给信封/base64 留 128KB），或对含 C0 控制字符/大量转义的内容直接判 `file_ref`；`CLIP_INLINE_MAX` 语义改为“编码后上限”；补“262144 字节全引号/全控制字符”的 golden vector，断言不超帧或转通道。 | 2.4.1、2.6.2、E1003 |
| ADF-23 | **medium** | ADR-02:615-617、:1120、:993 | 只规定“服务端接受 {N, N-1}”，未规定服务端响应帧用哪个 `v`、旧客户端（`ACCEPTED_VERSIONS=setOf(1)`）是否接受服务端的 `v=2` 帧。若 v=2 服务端对所有帧标 v=2，v=1 客户端按不变量 5 判 `E1001` 并断开，N-1 兼容不成立；`hello.ack.protocol` 只用于显示，未写“协商后所有帧用 min(v_client,v_server)”。 | 写明“连接建立时 `v = min(clientV, serverV)`，该连接所有帧（含 error/hello.ack）统一用该 v”；`ACCEPTED_VERSIONS` 分“服务端接受集合 {N,N-1}”与“客户端可解析集合 {1}”两套；补 v1 client ↔ v2 server、v2 client ↔ v1 server 两个集成测试。 | 2.4.8、2.10.2、2.9.1 |
| ADF-24 | **low** | ADR-02:11、:1264、:60、:137、:584、:779、:1119、:1206 | 文档一致性小项：①头部与 §7 引 DOC-00 v0.2，实际基线 v0.3（sha256 CDE9…），且 DOC-00 自身头部写 v0.1，追溯口径不一；②“5.4 风险 R4”不存在（风险在 §5 表）；③macOS 公证指向 2.10.3（实际是版本不匹配，应在附录 A D-05）；④`recevier` 拼写；⑤1119 行“旧端按…处理？——不：…”自问自答残留；⑥779 行 3 次失败“标记 E5002”，E5002 是 BUSY，语义错；⑦1206 行“2.10.3”同③。 | 统一引 DOC-00 v0.3（附 sha256）并注明 DOC-00 头部版本待其维护者修正；5.4→§5 R4；2.10.3→附录 A D-05；修拼写与半句；779 改 E5003/E5001；1206 同步。 | DOC-00 §5.2/§5.3；ADR 模板 §7 |
| ADF-25 | **low** | ADR-02:391、:860 | `file.finish` 在 2.4.4 表列“请求超时 30s、重试 1”，但 2.7.1 时序图注“无响应；finish 是单向终结”，二者矛盾；单向消息不应有超时/重试，否则发送方会等一个永不到的 ack。 | 改为“单向通知，无超时、不重试”；若确需确认，新增 `file.finish.ack`（消息总表 19→20，更新 2.4.4/2.4.5/6.1），并在状态机加 `Verifying → Completed` 的等待边。 | 2.4.4、2.7.1、2.8.3 |
| ADF-26 | **low** | ADR-02:1239、:1240、:1234-1245 | 6.3 只测“桌面 Set-Clipboard → 手机 logcat”一个方向；M4/2.1.3 要求“双向 P95<500ms”，但手机→桌面（受 IME 前台限制）没有采样方法；抓包命令 `tshark -T fields -e data` 不保证 TCP 重组/WS 负载，可能假阴性；故障注入缺磁盘满（E4003）、发送/接收进程 kill、双端同时复制、三节点环路、6 位码 5 次锁定、nonce 重放。 | 6.3 增手机→桌面 100 次采样（IME 前台，记录 copiedAt→桌面应用耗时）；抓包改 `tshark -z follow,tcp,ascii` 或按 stream 导出后检索；补上述 6 类故障用例；6.4 注明参考机 CPU/磁盘/网卡与“连续 3 次不达标即失败”。 | DOC-00 M4、2.1.3、6.2/6.4 |
| ADF-27 | **low** | ADR-02:72、:822-828、:30、:1135-1159、:1148 | ①72 行称“RS-01 §7 的 7 条限制…逐条给降级”，2.6.6 只覆盖第 1/5/7 条；第 2/3/4/6 条未处置（第 6 条部分由第 1 条覆盖）。②§3 备选未登记 LocalSend（RS-01 §5 实测 Apache-2.0、建议借鉴四件套）；30 行“没有可直接接管的协议实现”未解释为何 LocalSend 不能复用（Dart/Flutter，非 Kotlin），也未记录 NOTICE 义务。 | 2.6.6 表补全 7 条，逐条写“影响/降级/不涉及（归 ADR-01）”；§3 增 LocalSend 行（Apache-2.0，借鉴 mDNS/指纹/分块/续传，不复用 Dart 代码，若复用需保留 NOTICE 并登记 LG-00）；30 行改成“无 Kotlin 可直接接管的实现”。 | RS-01 §5/§7、C1、LG-00 |
| ADF-28 | **low** | ADR-02:81、:300-301、:993、:1289 | §1.5 与附录 B 写回退区间 `47820–47829`，2.3.5/Protocol.kt 只尝试 `47823–47829`，47820–47822 从未使用；“47820 为区间下界保留”与“共 6 次”自相矛盾。 | 统一为 `47823–47829`（删 47820 下界），或真的按 47823→47820 降序回退；同步 §1.5/2.3.5/Protocol.kt `TCP_PORT_RANGE`/附录 B；端口冲突测试覆盖 47823 被占。 | T20/T21、2.3.5 |
| ADF-29 | **low** | ADR-02:118、:142-150 | `jpackage --type app-image` 会把 jlink 生成的 JDK 运行时打进绿色目录，JDK 是 GPLv2+CE；118 行“仅运行时，不随代码分发”表述错误，命令也没有许可文本/源码获取说明。C1 的 GPL 禁令虽对 JDK 基线有默许，但分发义务（许可副本、源码获取）需在 LG-00 与产物中落地。 | 在 app-image/自解压 exe 中附 GPLv2+CE 许可与源码获取说明（`--license-file` 若对 app-image 无效，则在 README/安装页提供）；LG-00 增 JDK 运行时条目（GPLv2+CE，例外理由）；118 行改为“随 app-image 分发运行时，需履行 GPLv2+CE 义务”。 | C1、DOC-00 §6 JDK 基线、LG-00/C10 |

**统计**：29 条 findings = blocker 3、high 8、medium 12、low 6。

## 已核验通过项

### 1. 契约一致性

- **包名与模块边界**：`com.erci.link` 出现在桌面产物/包标识/主类/macOS Keychain service（ADR-02:18、:137、:145、:730），与 DOC-00:35 的 `com.erci.link` / `com.erci.ime` 分工一致；`:core-protocol` 8 个文件 + 4 个平台接口（`ClipboardBridge`/`FileSink`/`DeviceInfo`/`KeyProtector`）零 Android/Compose/Ktor 实现依赖，由 `TransportFactory` 抽象把 Ktor 留在 `:app-desktop`（ADR-02:128、:225-231、:1005-1020），C8 判据“无 ANDROID_HOME 跑 `:core-protocol:test`”写明（ADR-02:231）。
- **发现与端口**：mDNS `_erci-link._tcp`（TXT 8 字段、`id/name/platform/version/protocol/fingerprint/port/caps`）、TCP 47823、UDP 48100、单端口承载 WS + blob、回退 47824–47829、二维码载荷 `erci://pair` 参数表完整（ADR-02:101、:247-260、:282-304、:993），与 T20/T21 一致。
- **剪贴板图片只走文件通道**：`ClipKind.image` 保留枚举但首版一律 `E3003`（ADR-02:58、:404、:579）；图片/大文本按 `file.offer` 引用走文件通道（ADR-02:38、:773），与 DOC-00 §2.4“图片随文件传输通道走”一致。
- **D-04/D-05/D-07 落点**：附录 A 逐项关闭，D-04 三层发现 + 不叠 TLS、D-05 三平台同版本/本期不公证、D-07 `app-image` 无 MSI（ADR-02:1274-1276）；附录 B 第 3/4/5 问与 RS-01 §9 第 4/5 问均有回答（ADR-02:1277-1281）。
- **C1 GPL 禁令**：新增依赖仅 JmDNS（Apache-2.0）、JNA（取 Apache-2.0 分支）、BouncyCastle（MIT 式），无 GPL/LGPL/AGPL/SSPL 代码引用（ADR-02:64、:126、:1179）；KDE Connect 仅存在于 RS-01 §5 的只读许可调研，ADR-02 未引用其代码；LocalSend 只作为“思路”出现（ADR-02:1148，备选登记缺失见 ADF-27）。

### 2. 协议可实现性

- **19 类消息与字段**：`hello/hello.ack/pair.request/pair.confirm/pair.reject/device.revoke/clipboard.push/ack/pull/file.offer/accept/chunk/chunk.ack/progress/finish/cancel/ping/pong/error` 均有方向、明文位、承载、幂等、超时、重试列（ADR-02:371-397）；除 `file.chunk.ack` 的数据类缺失（ADF-19）外，17 类有 `@Serializable` 签名，必填/可空/类型明确（ADR-02:409-557）。
- **错误码**：实际 25 条（1001–1007 共 7、2001–2006 共 6、3001–3003 共 3、4001–4006 共 6、5001–5003 共 3），逐条带 retryable 列与对端处置（ADR-02:562-588）；任务书口径“23 条”与文档不符，按文档 25 条核验，不作为 ADR 缺陷，但建议 2.4.6 标注条数（并见 ADF-20 的布尔化问题）。
- **`id`/`seq`/`ts` 语义**：`id` 为 26 字符 ULID、300s 幂等缓存；`ts` 为 epoch 毫秒 + 偏移校正；`sid`/`nonce`/`ct`/`payload` 的必填关系写在不变量 1–7（ADR-02:342-360）；`seq` 方向缺陷见 ADF-02，`ts` 校正缺陷见 ADF-06。
- **粘包/并发/背压**：WS 文本帧一帧一 JSON，`encodeFrame` 单行、`decodeFrame` 单帧、无长度前缀流（ADR-02:328-333、:1026、:1096）；`Channel(capacity=64)` 背压、50 msg/s 限速、WS 512KB 与 blob 1MB+28 上限、同文件块严格顺序/不同文件 2 并发（ADR-02:183、:610、:759、:566）。

### 3. 安全

- **4-DH 参数**：X25519（RFC 7748）、全零公钥拒绝、HKDF-SHA256（RFC 5869）、32B 随机 salt、`info=erci/session/v1` 与 `erci/pair/v1` 域分离、AES-256-GCM 96-bit nonce/128-bit tag、AAD 规范串、2h/4GiB 轮换、内存清零、`SecureRandom` 回退（ADR-02:656-670）；密钥材料拼接顺序问题见 ADF-01。
- **nonce 唯一性**：12B `SecureRandom`、单密钥 2^32 消息上限；按生日界估算碰撞概率约 2^-33（NIST SP 800-38D 对随机 96-bit IV 的 2^32 上限一致），对局域网 2h/4GiB 轮换的实际消息量可接受（ADR-02:665-666）；blob 侧未纳入缓存见 ADF-12。
- **重放与时钟**：±30s 窗口 + nonce 集合 + seq 水位 + id 幂等四件套（ADR-02:719-722），威胁模型 T3 有对应单测（ADR-02:753）；窗口对 `hello` 的 bootstrap 缺陷见 ADF-06。
- **密钥存储**：Android Keystore `erci_link_kek`（AES-256-GCM、`setRandomizedEncryptionRequired`、别名与参数具体）、Windows DPAPI `CRYPTPROTECT_UI_FORBIDDEN`、macOS Keychain、Linux `secret-tool`，各有失败降级与“不落明文”约束（ADR-02:728-733）；macOS argv 暴露见 ADF-21。
- **撤销/换机闭环**：`trusted.json` 结构、三条撤销路径、`revoked` 与删除的区别、5 类换机场景、唯一迁移路径“用户口令导出的加密历史”均已写死（ADR-02:711-715、:735-745）。
- **威胁模型**：T1–T9 逐条给攻击者能力、影响、可验证对策与残余风险（ADR-02:749-759），`pair.request` token 明文的局限被诚实登记（ADR-02:707），但其缓解论证有误（ADF-03）。

### 4. 状态机

- 三张 Mermaid 状态机与两张时序图齐备（连接 2.8.2、传输 2.8.3、剪贴板发送侧 2.6.1、配对 2.5.4、文件 2.7.1），附录 C 有图索引（ADR-02:1307-1317）。
- 剪贴板三件套 `origin` 永不回推 + 5s/16 条 `(origin,hash)` 守卫环 + 每 peer 最近 5 条 hash 去重，覆盖单机回环、双机乒乓、三机环路、网络重试与重复复制（ADR-02:798-804）；接收侧分支写明“origin==self 丢弃 → hash 已应用丢弃 → 暂停/隐私回 E3002 → 写剪贴板并置守卫 → 回 ack(true)”（ADR-02:784）。
- 传输态包含 Offering/Accepted/Transferring/Paused/Verifying/RetryingHash/Completed/Failed/Cancelled/Rejected/Expired（ADR-02:965-985）；连接态包含 Idle/Discovering/Dialing/Handshaking/Pairing/Securing/Online/Degraded/Reconnecting/Suspended（ADR-02:939-960）。缺边见 ADF-15，`Securing→Online` 门控见 ADF-11。
- 全互联拓扑决策给出星型/全互联对比与 N≤8、最多 28 条会话的量化（ADR-02:806-813）；三节点冲突的收敛口径见 ADF-14。

### 5. 文件传输

- 1MB 分块、单文件 4GiB、单次 offer ≤200 条、totalSize ≤16GiB 软上限、整文件 SHA-256、分块明文 SHA-256、同文件严格顺序、不同文件 2 并发（ADR-02:867-878、:608-611）。
- `receivedOffset` + `.erci.meta` sidecar + `.part` + `ATOMIC_MOVE`（跨卷退化路径已写明）；启动清理 >7 天残留；cancel/abort 删 `.part` + `.meta`（ADR-02:872-888、:918）。
- 桌面路径清洗（拒绝 `/ \ : * ? " < > |`、`..`、隐藏名、>255 字节）、同名不覆盖 `name (1).ext`、不写用户指定目录外（ADR-02:893-895）；目录传输 `relPath`、空目录跳过、符号链接不跟随、>200 条提示分批（ADR-02:909-912）。
- 手机侧 29+ 走 `MediaStore`（`IS_PENDING`，无需存储权限）、26–28 私有目录 + FileProvider，与 C3“不申请存储权限”一致（ADR-02:901-905）。
- 4GB 上限与 Android 分区存储自洽；`Int` 溢出问题见 ADF-07，崩溃顺序见 ADF-08/ADF-18，块级错误码见 ADF-09。

### 6. 性能与测试

- P50<300ms/P95<500ms（对齐 DOC-00 M4）、≥30MB/s、安装目录 ≤120MB、冷启动 ≤2.5s、RSS ≤220MB、空闲 CPU ≤1% 均给目标与测量命令（ADR-02:1251-1258）；30MB/s 给出“1MB 块 + 2 并发 + keep-alive + 每 16MB fsync”的可行性说明与瓶颈判断（ADR-02:1258）。
- 纯 JVM 验证矩阵：golden vector、7 条不变量、RFC 5869/7748/NIST SP 800-38D 向量、AAD 篡改、重放、ChunkAssembler、JaCoCo ≥80%（ADR-02:1214-1222）；双 JVM loopback + `FaultyTransport`（丢包/延迟/乱序/连接重置）与 5 个集成用例（ADR-02:1226-1232）。
- 真机清单覆盖冷启动发现、双向文本、抓包无明文、1GB 续传、未配对设备、时钟漂移、二维码过期、文件夹传输（ADR-02:1236-1245）。测试缺口（单方向延迟、抓包重组、故障注入种类）见 ADF-26。

### 7. 文档质量

- ADR 模板 7 章齐全（1 背景、2 决策、3 备选、4 后果、5 风险、6 验证、7 关联），头部含编号/状态/版本/日期/决策者/上游/下游；状态“提议 Proposed”符合 DOC-00 状态枚举（ADR-02:3-14、:26、:1135、:1163、:1196、:1210、:1262）。
- 无“待定/TODO/TBD/回头再说”类悬空（全文检索未命中）；结论均有数值、命令或判定标准；附录 B 把 18 组常量集中登记（ADR-02:1284-1305）。
- §1.5 口径校正表存在，逐项登记与任务书/RS-01 草案的差异（mDNS 类型、47823、256KB/262144、图片不跨端、P95、D-03 编号、TLS、历史落盘），并说明以 DOC-00 为准（ADR-02:74-88）。
- 与 DOC-00 的数值无实质冲突：262144/512KB/1MiB chunk/4GiB/200 条/7 天/8 台/30s/4096/16 条/5s/32 条/10 分钟/47823/48100 均可回溯到 T17/T20–T23/T33/T34/T40；`ClipboardPush.size` 与 4GiB 的冲突单列 ADF-07。
- 无 GPL 代码引用；KDE Connect 仅在 RS-01 只读文档中出现，ADR-02 未引用其实现；LocalSend 仅提“思路”（备选登记缺失见 ADF-27）。
- 文档质量小项（DOC-00 v0.2 引用、5.4/2.10.3 交叉引用、`recevier`、1119 行半句、779 行 E5002 误用）合并为 ADF-24，均为低优先级编辑问题。

## 复核建议

1. 先修 ADF-01/02/03 三个 blocker，再复审一次协议章节（2.4/2.5）；这三项决定 `:core-protocol` 能否开工与 M4 配对能否验收。
2. ADF-05/06/07/08/09/10/11 与 blocker 同批修，因为它们会改动消息表、错误码表、状态机与 Android 权限清单，返工面最大。
3. medium 项可在实现前以“契约补丁”方式收敛；low 项随文档编辑一并处理。
4. 复审时以本文件“已核验通过项”为回归基线，避免修复引入新的 DOC-00 数值冲突。

## 附：核验方法

- 逐行通读 ADR-02 全 1317 行；对 19 类消息、25 条错误码、3 张 Mermaid、6 个附录表逐项对照 DOC-00（v0.3，sha256 实测）与 RS-01 §5/§6/§7/§9。
- 用 `Select-String` 检索 ADR-02 中 `GPL`/`KDE`/`LocalSend`/`Syncthing`/`待定`/`TODO`/`TBD`/`5.4`/`2.10.3`/`recevier`/`FileChunkAck`，确认无 GPL 代码引用、无悬空表述、交叉引用错误位置。
- 用 `Get-FileHash` 校验 DOC-00 与任务给定 sha256 一致（CDE993B7…）；ADR-02 sha256 为 14E583C6…，未被修改。
- 评审只读：未改动 ADR-02、DOC-00、代码或其它文档；本文件为唯一新增产物。
