# ADR-02 第三轮（收口）评审 · 结论：reject

| 项 | 值 |
| --- | --- |
| 评审对象 | `docs/adr/02-桌面端与跨端同步架构.md` **v1.3** |
| 实测尺寸 | 176,054 B / 1,617 行 / UTF-8 无 BOM、LF |
| 实测 sha256 | `E523A27D7AA7D3FD744F97851B1D08720196F155D22F6451B8FA57D222CFE380`（与派发单一致） |
| 评审轮次 | 第三轮（收口），标准“能否转 Accepted” |
| 评审人 | 独立终审员（未参与撰写与整改） |
| 日期 | 2026-12-13 |
| 结论 | **reject**（剩余 blocker 0 / high 2） |
| 上游基线 | DOC-00 **v0.9** 60,504 B / 630 行 / `741F62A0368D281A0076B46F910C0D54D6A5185BED4E59BA756388167C52F695`（实测一致，文中 5 处引用均为此值） |
| 同批文档 | ADR-01 v1.2（194,125 B / 1,855 行 / `21DA4505…`）、ADR-03（119,537 B / 968 行 / `07896AD1…`） |
| 输入材料 | `docs/review/02-ADR-02-findings.md`（29 ADF）、`docs/review/02r-ADR-02-rereview.md`（22 NR） |

---

## 1. 结论与理由（一句话）

51 条台账条目**读正文逐条核对，50 条真闭环**（NR-04 半闭环）；**无新 blocker**，但**存在 2 条 high**：①2.5.4 配对时序第 842 行 `hello.ack(trusted=true)` 与本节 871 行“`state==pending` 一律回 `trusted=false`”及 NR-04 台账“pending 期间 `trusted=false`”直接冲突；②附录 B 第 1594 行把 `SEQ_EXEMPT_TYPES` 写成 6 类，与正文 3 处 + 不变量 3 + `BidirectionalSeqTest` 的“唯一 `pair.confirm`”冲突，且附录自称“实现时以此为准”。两条都是协议契约级、单点可改，但按 pass 门槛（“51 条全闭环 + 无新 blocker/high”）**必须 reject**。

---

## 2. 闭环统计（以正文证据为准，不以台账自证）

| 分组 | 台账状态 | 实质判定 | 说明 |
| --- | --- | --- | --- |
| ADF-01…ADF-29 | 29 fixed | **29 闭环** | 抽查 ADF-03（2.5.4 三件套论证 :873-876）、ADF-05（:863 密钥例外）、ADF-06（:855/:1509 bootstrap 不校验 `ts`）、ADF-13（:969/:975 守卫环口径已改写入事件 ≤10/s×5s=50、128=2.56 倍）、ADF-14（:992 全序 `(ts,origin)` 删“近同时”例外）、ADF-15（:1159 `Offering --> Cancelled`）、ADF-17（:1077/:931 `E4008` 整条拒绝）、ADF-23（:749 `v_conn=min` + :1536 v1↔v2）、ADF-25（:486/:1604 `file.finish` 无超时）、ADF-26（:1519 `tshark -z follow,tcp,ascii`）、ADF-29（2.1.2 许可步骤）均已落笔 |
| NR-01…NR-22 | 22 fixed | **21 闭环 + 1 半闭环** | NR-01 闭环（:642-652 四值/必填无默认、:485 出处 #14（`file.finish` 为 #15、`file.cancel` #16，不再错标 #16）、:1182 `ignoreUnknownKeys=false` 兼容说明、:1493 `FileProgressGoldenTest`）；NR-02 闭环（:451/:891/:1243/:1593 5 类一致，唯一真源 `Protocol.kt`）；NR-04 **半闭环**（三阶段 :867-869、撤销清 pending :887、`PairConfirmTimeoutTest` :1510 都在，但**时序图第 842 行自相矛盾**，见 P-01）；NR-07、NR-09、NR-12、NR-17、NR-21 均已闭环 |
| 合计 | 51 fixed | **50 全闭环 / 1 半闭环** | 台账“全部 fixed”与正文基本相符，唯一的账实差异就是 NR-04 |

台账外新增缺陷（本轮首见）：**1 high + 3 medium + 3 low**（P-02、M-01…M-03、L-01…L-02）。

---

## 3. 剩余 blocker / high

### P-01（high）配对时序 `trusted=true` 早于 pin 提交，与 NR-04 的安全闸门冲突

**位置**：2.5.4 `docs/adr/02-桌面端与跨端同步架构.md:842`（时序图）、`:871`（规则）、`:140`（NR-04 台账）、`:1501`（`PairFlowTest`）。

**证据（原文）**：

- `:839` `Note over D: pin 先写 pending（trusted=false），此刻不直接信任（NR-04）`
- `:842` `D-->>P: hello.ack(role=listener, sid', sessionSalt', trusted=true)`
- `:843` 手机才发出**第一个密文帧** `session.ready`
- `:846` `Note over D: 10s 内收到 P 的首个密文帧（session.ready…）→ pin 由 pending 提交为 trusted（NR-04）`
- `:871` “`state==trusted && pin 完整` 才回 `trusted=true`；**`state==pending` 一律回 `trusted=false`**（否则手机重连会被当成已信任，绕过第 2 阶段的提交）”
- `:140` NR-04 台账：“`pending`（10s 期限，**期间 `trusted=false`**）”
- `:1501` `PairFlowTest`：“完整配对 → 重连 → **首帧密文** → 断言 pin 落库、`trusted=true`”

**矛盾**：第 842 行回 `trusted=true` 的那一刻，桌面尚未收到任何可解密密文帧（首个密文帧在第 843 行才到），按 `:867` 该 pin 仍是 `pending`。因此图与 `:871` 的规则、与 NR-04 台账、与 `PairFlowTest` 的断言（“首帧密文之后才 trusted”）三处同时冲突。实现者若按图落码，`:871` 这条被命名为“防止绕过第 2 阶段提交”的校验在该路径（正是它点名的“手机重连”）上成为死代码；若手机在 842 后、843 前掉线，则手机侧以为已配对、桌面侧 10s 后回滚删除 → 出现**反方向的半边信任**（重连后手机不再发起配对，用户看到“同步收不到、被要求重新配对”）。

**定级说明**：判 high 而非 blocker——它不构成配对认证绕过（pin 落库仍需用户 SAS 比对，`:837`/`:840`），且 `:871` 已给出正确规则，修法是单点。但它落在 NR-04 的核心闸门上，属“会导致错误实现的契约冲突”，不可放过。

**必须修法（任选其一，推荐 a）**：
- **a**：`:842` 改为 `hello.ack(..., trusted=false)`，并在 `:846` 后补一句：pin 提交发生在本手机首个可解密帧之后，桌面**不回送新的 `hello.ack`**；手机侧 `trusted` 以本地 pin + 收到桌面 `session.ready` 为准。
- **b**（不推荐）：把提交前移到 `:841` 的 `hello(trusted=true)` 处——这会退回“只要自称已配对就信任”的旧缺陷，明确削弱 NR-04。

**验收断言**：`:871` 与图逐字一致；新增/改写用例：手机在 842 后立即断开（不发 `session.ready`）→ 断言桌面 `hello.ack` 的 `trusted=false`，且 10s 后 pin 删除。

### P-02（high）附录 B 的 `SEQ_EXEMPT_TYPES` 写成 6 类，与正文“唯一 `pair.confirm`”冲突

**位置**：附录 B `docs/adr/02-桌面端与跨端同步架构.md:1594`（标题为“本文引用的关键常量（**实现时以此为准**）”）。

**证据（原文）**：

- `:1594` “`PLAINTEXT_TYPES` / `SEQ_EXEMPT_TYPES` | 7 类 / `{hello,hello.ack,pair.request,pair.reject,pair.confirm,session.ready}`（`pair.confirm` 走 `kPair`，见不变量 8）”
- 与之冲突的四处：`:448` `SEQ_EXEMPT_TYPES = {pair.confirm}`；`:453` “**唯一例外**”；`:863` “③ `seq` **免填**（`SEQ_EXEMPT_TYPES={pair.confirm}`）”；`:1240` `SEQ_EXEMPT_TYPES = setOf("pair.confirm")`；台账 `:132` 亦写“`SEQ_EXEMPT` 单元素”。

**后果**：若实现者按附录取 6 类，则 `hello`/`hello.ack`/`pair.request`/`pair.reject`/`session.ready` 可合法缺 `seq`——与不变量 3（`:444` `ct ⇒ nonce && sid && (seq || type∈SEQ_EXEMPT)`）的意图和 `BidirectionalSeqTest`（`:1507` 依赖 `seq` 必填、乱序/回退即 `E2005`）直接打架；两套实现会得到不同的帧合法集，属协议契约级不一致。`session.ready` 尤其危险：它是密文控制帧，若进豁免集，`Securing→Online` 门控（`:491`、`:845`）失去序号语义。

**必须修法**：`:1594` 改为 “`PLAINTEXT_TYPES` / `SEQ_EXEMPT_TYPES` | 7 类 / `{pair.confirm}`（唯一元素；`session.ready` 是密文帧，**必须带 `seq`**，不得进豁免集）”，跨列为 `2.4.1、2.4.2、2.9.2`。

**验收断言**：全文 `SEQ_EXEMPT_TYPES` 命中行（:132/:448/:863/:1240/:1594）取值一致；`InvariantTest` 增负例“`hello` 缺 `seq` → `E2005`”。

---

## 4. medium 观察（不阻塞 Accepted，但建议同一批改掉）

| ID | 位置 | 问题 | 改法 |
| --- | --- | --- | --- |
| M-01 | `:132`、`:160` | 1.6 的统计段落被 1.6.1/1.6.2 两张表劈成两截：`:132` 结尾停在“……不存”，`:160` 尾部又挂着一截“…… 个（`hello.ack.sessionSalt`、`hello.ack.pairNonce`、`FileProgress.status`）。”（含悬空双空格） | 把两段合并到 1.6.2 表之后，或删掉残句 `个（…）` |
| M-02 | `:1111` vs `:867` | `pending` 同名两义：2.8.1 写“用户已点配对但 `pair.confirm` 未回，5 分钟后自动回 `unknown`”；2.5.4 写“用户已确认 SAS、`pair.confirm` 已下发、`pendingDeadline=now+10s`”。期限（5min/10s）与前置条件（confirm 未回/已发）都不同，`revoked` 与“删除”的区分（`:886`）也依赖此义 | 2.8.1 改为“`pending` = 存在未提交的 pin（2.5.4 第 1 阶段，10s 定时器）”；若确需 UI 兜底，写明“UI 层 5 分钟无响应回 `unknown`，与协议层 10s 定时器是两层” |
| M-03 | `:1041` vs `:486`/`:1166` | 2.7.1 的 Note 写“一致→完成，不一致→该文件 `offset=0` 重传”，与 #15“`file.finish` **不触发任何状态迁移**”及 2.8.3“`Verifying --> Completed` 的唯一触发是接收方 `file.progress{status=completed}`”口径不一 | Note 改为“`file.finish` 仅供发送端本地核对：一致→本端记账；不一致→以接收端 `file.progress(failed, E4007)` 为准发起重传” |

---

## 5. low 观察

| ID | 位置 | 问题 |
| --- | --- | --- |
| L-01 | `:847` | Note 自指：“桌面投递时序见本节末‘pin 落地与回滚’；桌面侧时序见 2.5.4 末段”——后半句与前半句同指 2.5.4 末段（该 Note 本身就在 2.5.4 内），删后半句即可 |
| L-02 | `:1198` | “只依赖 Ktor **接口**（见上方‘传输抽象’）”，而“传输抽象”小节实为 **表下方的** :1202 起，方位词错 |

---

## 6. 专项核查结论

### 6.1 结构与回归（全部通过）
- 围栏 36 行 = 18 对，全闭合；Mermaid **5 块**（附录 C 索引 7 图 = 5 Mermaid + 2 ASCII，逐项对应）。
- 表格 pipe 一致性：全文件 0 处列数不匹配；标题层级 0 处跳级（`#### 5.1` 已改 `###`，NR-22 闭环）。
- 禁用串全 0 命中：`9C8D729A`、`75a2a40a`、`159,246`、`待定`、`TODO`、`TBD`、`ACSL`、`⏳`。
- 版本引用仅 `v0.1/v0.7/v0.8/v0.9`，基线引用 5 处统一为 v0.9 + `741F62A0…`（`:11`/`:125`/`:148`/`:1472`/`:1556`），NR-12 闭环。

### 6.2 契约一致性
- **与 DOC-00 逐项比对通过**：T17（200 条/7 天/≤1MB/AES-256-GCM）、T18（仅局域网/基于配对信任/不经服务器）、T19（X25519+二维码或 6 位码+本地持久化）、T20（`_erci-link._tcp`:47823 + UDP 兜底）、T21（托盘 + 47823）、T22（1MB 分块/SHA-256/4GB）、T23（`receivedOffset` 对齐）、T33（安装级 UUID + 型号）、T34（X25519 + AES-256-GCM + 96bit nonce）、T40（6 位/300s/5 次）；C3 权限 11 项 → 本 ADR 9 项（去掉 2 项语音权限，**无多无少**）；C4 桌面 RSS ≤220MB、C5 安装 ≤120MB、C8 `:core-protocol` ≥80%、C9 日志脱敏、M4 三条验收（>3s/>95%/重启保持信任、P95<500ms、1GB 续传哈希一致、抓包见密文）在 `:1534`/`:1535`/`:1519`/`:1521` 逐条有对应。
- **派发单里的“§3.5”在 DOC-00 v0.9 中不存在**：DOC-00 模块章只有 3.1–3.4（3.4 为 `:core-engine` 接口契约，与本 ADR 无交集）。故“帧头/enum/错误码/文件分块/时钟同步与 §3.5 逐字一致”改为对上述 T 项 + C 项 + ADR-01 核对，结论：一致。
- **与 ADR-01 无冲突**：ADR-01 `A-13`（剪贴板历史 200/7 天、字段级 AES-256-GCM、Keystore 密钥不迁移）与本 ADR `:42`/`:89`/`:1012-1019`（历史本机加密、**不跨端**、`kHist` 由 Keystore/DPAPI/Keychain 包裹）同向；ADR-01 “跨端入站只进面板、点一下才上屏、隐私模式双向停用” 对应本 ADR `:994`；端口/服务名/包名无冲突。
- **v1 无跨语言帧**：全文 0 处 ACSL/第二套帧定义，`Frame` 为单一 WS 帧 + HTTP `POST /v1/blob` 数据通道（`:484` `file.chunk` 明确永不作为 WS 帧）。

### 6.3 安全
- 配对：token 不上线（只发 `tokenId` + `proof`），SAS 6 位、`sasHint` 仅预填（`:564`/`:858`），**SAS 为用户最终闸门**（`:876`），6 位码明确降级为便捷通道、限速键 `(源IP, tokenId)`（`:880`）。
- token/密钥不落盘：`identity.bin` 0600 + DPAPI/Keystore/Keychain 包裹（`:902-904`），macOS 不走 `security` CLI（ADF-21 闭环），kHist 双端不同实现但都不明文落盘（`:1017`）。
- `pair.request` 明文、无密钥（`:474`、`:878`“已知局限”诚实登记）。
- 重放绑定全序：不变量 3/4（`:444-454`）、nonce 注册表 16384/300s 与 blob 块共用（`:1599`）、`(ts,origin)` 全序无例外（`:992`）。
- 唯一安全口径缺口即 P-01（pin 提交时序）。

### 6.4 可执行性
- 6.3 的 20 条场景均给**可直接照跑的命令**并与阈值自洽：`Measure-Command` 冷启动 <3s（`:1517`，对齐 DOC-00 M4）、`Set-Clipboard` + `adb logcat -d -s ErciIme:V` 双端 P50<300ms/P95<500ms（`:1518`/`:1525`，对齐 M4 的 P95<500ms）、`tshark -i Wi-Fi -f "tcp port 47823" -z follow,tcp,ascii,0` 搜 `e2e-` 0 命中（`:1519`）、1GB 续传（`:1520`）、时钟 `Set-Date` +5min（`:1522`）、磁盘满 `E4003`/507（`:1526`）、`taskkill /F`（`:1527`）、配对 ≥38/40=95%（`:1534`，对齐 M4 ≥95%）、重启仍信任（`:1535`）、v1↔v2 双向（`:1536`）。
- 端点自洽：`WS /v1/ws`、`POST /v1/blob`、`GET /v1/ping`（`:382`）、单实例 `POST 127.0.0.1:47830/ctl/activate`（`:268`）、端口回退 47823–47829（`:382`）与 `:1604` 的 `chunk 30s` 一致。
- 注：`scripts/e2e/` 只作为目录约定出现（`:1513`），文档**未点名具体脚本文件名**（派发单提到的 `protocol-section-test.sh` 在文中不存在），“脚本化”目前停在“命令 + 目录”一级，不阻塞 Accepted。
- 28 个错误码（`:686-717`，= 7+7+3+8+3）在正文均有触发点与处置口径，且 `E2007`(12 处)/`E4007`(9 处)/`E4008`(7 处) 均有用例（`:1531`、`:1494`、`:1511`）。注：派发单所称“28 条 checklist”在全库文档中无此表述，应理解为这 28 条错误码；按该口径**已逐条有处置或用例**。

---

## 7. 转 Accepted 的前置条件（改完即可，无需第四轮全量）

1. 修 P-01（`:842` 改 `trusted=false` + `:846` 后补 commit 后的状态说明），使图与 `:871`、`:140`、`:1501` 四处一字不差地一致。
2. 修 P-02（`:1594` 改 `7 类 / {pair.confirm}` 并注明 `session.ready` 必须带 `seq`）。
3. 同批处理 M-01/M-02/M-03（建议）、L-01/L-02（可选）。
4. 复验（以下命令可直接照跑，判据写死）：

```powershell
# 结构与回归
(Get-Content 'docs\adr\02-桌面端与跨端同步架构.md' -Raw).Length
Get-FileHash 'docs\adr\02-桌面端与跨端同步架构.md' -Algorithm SHA256
Select-String -Path 'docs\adr\02-桌面端与跨端同步架构.md' -Pattern 'SEQ_EXEMPT_TYPES'   # 5 处取值必须唯一，均为 {pair.confirm}
Select-String -Path 'docs\adr\02-桌面端与跨端同步架构.md' -Pattern 'trusted=true|trusted=false'   # 2.5.4 图内只允许 841 行出现一次 trusted=true
Select-String -Path 'docs\adr\02-桌面端与跨端同步架构.md' -Pattern '```' | Measure-Object   # 必须偶数且 =36
```

5. 由整改方回写 1.6.2 表新增两行（P-01/P-02 来源即本文件），并把头部版本升 `v1.4`、状态仍 `Proposed`，**由本轮评审员做一次 delta 复验**（只看 2.5.4 图、附录 B、1.6.2 三处），通过后转 `Accepted`。

---

## 8. 方法说明（可复现）

- 哈希/字节/行数：`Get-FileHash`、`wc -c`/`wc -l`（Git Bash 交叉核对，两次结果一致）。
- 结构：自写脚本逐行扫描围栏、表格（按块比对 `|` 计数，跳过代码块）、标题层级、禁用串、版本/sha 字面量。
- 闭环核验：**不读台账结论，逐条定位正文落点**（每条 ADF/NR 都回到它声称的位置读原文，再判断是否“真闭环”）。
- 契约核验：DOC-00 全文标题扫描 + 关键段落（§2.2、3.1、3.4、§4、§7 M4、C3–C10、附录 A/B）逐条摘录比对；ADR-01 用关键词定位边界段（A-13、剪贴板、跨端）。
