# ADR-02 v1.4 delta 复验（02r3b）

- 对象：`docs/adr/02-桌面端与跨端同步架构.md` **v1.4**
  - 实测 **180,145 B / 1,633 行 / sha256 `40E0D2B3A836C1DFAE411A7BE79CAFD143D419ED293022E18256F104F75DC1D8`**，UTF-8 无 BOM（与派发值一致）。
  - v1.3 对照：176,054 B / 1,617 行 / `E523A27D…CFE380`（本会话第三轮已出 `02r3-ADR-02-accept.md`，结论 reject）。
  - v1.3→v1.4 声明改动 7 处：P-01、P-02、M-01、M-02、M-03、L-01、L-02（对应 1.6.3 台账 7 行）。
- 契约基线：`docs/00-术语表与全局约定.md` 60,504 B / 630 行 / `741F62A0368D281A0076B46F910C0D54D6A5185BED4E59BA756388167C52F695`（v0.9）。

## 结论：**pass**

- 本轮性质：**delta 复验**，不做全量重读。核查范围为“7 处改动本身 + P-01/P-02 两处 high 重核 + 结构/契约回归抽查”；51 条闭环结论沿用 `02r3-ADR-02-accept.md` 的逐条正文核验，本报告不对其重新背书，也不存在“delta 通过即等于全量再审一遍”的效力。
- P-01、P-02 两处 high 均已真修（逐字核对见下），无“看图写死代码”的空间。
- M-01/M-02/M-03/L-01/L-02 五处均按台账描述落地，未牵出新的不一致。
- **新 blocker：0；新 high：0。** 转 Accepted 的前置已清，仅剩 OQ-1/OQ-3 两条外部依赖（见末节）。

---

## 一、P-01（配对 pin 三阶段 × `hello.ack.trusted` 自相矛盾）——已修

四处证据逐字对齐，构成一条可直接落码、无需读图猜的闭环：

| 位置 | 内容（原文摘录） | 作用 |
| --- | --- | --- |
| `:852` | `Note over D: pin 先写 confirmPending（trusted=false）` | 阶段①入口：pin 只写“待提交”，不写 trusted |
| **`:855`** | `D-->>P: hello.ack(role=listener, sid', sessionSalt', trusted=false)` | 重连 ack 的**取值被写进消息行**（不再靠图注暗示） |
| **`:856`** | `Note over D: 此刻 pin 仍处 confirmPending（10s 期限未到），trusted 仍为 false（P-01：首帧密文 commit 后才转 true）` | 把“为什么是 false”固定在时序上 |
| `:860` | `Note over D: commit：pin.state=trusted、trusted=true；应用规则 2.5.5` | 阶段②唯一翻转点 |
| `:861` | `Note over P,D: commit 之后：桌面侧 pin.state=trusted、trusted=true…手机侧在自身确认 SAS 时已置 trusted，因此本时序里 trusted 首次为真发生在本步` | 消解“双方 trusted 不对称”的疑问 |
| **`:886`** | `…检查 pin.state==trusted && pin 完整（staticPub/fingerprint 匹配）才回 trusted=true；state==confirmPending 一律回 trusted=false（与 :855 的时序一致）` | 服务端校验规则与图同值 |
| `:140` | 台账 NR-04 写 `confirmPending`（10s 期间 trusted=false）、`:166` P-01 行 | 台账与正文同词 |
| **`:1516`** | `PairFlowTest：完整配对 → 重连 → 断言此时 hello.ack.trusted=false、pin 为 confirmPending（P-01 负向）→ 发首帧密文 → 断言 trusted=true（正向）` | 正负断言都钉住，改回 true 会红 |
| `:1525` | `PairConfirmTimeoutTest` 用 `state=confirmPending` | 超时用例与新状态名一致 |
| `:882`–`:884` | 三阶段：1. **confirmPending**（10s 计时、收到首个可解密密文即 commit）/ 2. **commit** / 3. **rollback**（超时删除 pin、回滚） | 与首轮要求的三阶段完全对应 |

“看图写死代码”的残余空间已消失：`trusted` 的取值在消息行（:855）、规则（:886）、测试（:1516）三处同值同词，图注只作解释；即便读者跳过 Mermaid，也能只凭 :886 + :1516 写出实现与断言。

## 二、P-02（附录 B `SEQ_EXEMPT_TYPES` 6 类与不变量 3 矛盾）——已修

- 附录 B 拆为两行：
  - **`:1609`** `PLAINTEXT_TYPES` = **7 类** `hello/hello.ack/pair.request/pair.reject/ping/pong/error`（**不含** `pair.confirm`）；
  - **`:1610`** `SEQ_EXEMPT_TYPES` = **单一取值 `{pair.confirm}`**，并注明“`session.ready` **必须带** `seq`（它已在 `kSession` 之后），与不变量 3 和 `BidirectionalSeqTest` 一致”。
- 正文侧同集合三处一致：`:469` `PLAINTEXT_TYPES`（唯一明文 7 类……`pair.confirm` 不在该集合；`session.ready` 与其余业务帧一律密文）、`:471` 常量落地 `setOf("hello",…)` 且断言 `size == 7`、`:1255` `val SEQ_EXEMPT_TYPES = setOf("pair.confirm")`。
- 不变量 3 物化在 `:461`（`session.ready` 属业务帧、非豁免）。
- 不变量 8 与 2.5.4 保留：`pair.confirm` 密文但密钥 `kPair`、`seq` 免填——与“豁免单值”自洽（豁免集只影响 seq，不影响密文要求）。
- `BOOTSTRAP_TYPES`（`:1205`，5 类、唯一真源）未被本次改动波及，两处引用仍一致。

结论：附录 B 不再是自相矛盾的第二真源，`BidirectionalSeqTest` 与实现常量同值。

## 三、其余五处

| 编号 | 台账声明 | 复验 | 判定 |
| --- | --- | --- | --- |
| M-01 | 1.6 统计段合回、残句删除 | `:132` 句子完整（“…`ACCEPTED_VERSIONS`）、新增字段 3 个（`hello.ack.sessionSalt`、`hello.ack.pairNonce`、`FileProgress.status`）。”）；`:160` 收于“合计 58 条全部闭环、零‘不修’”后直接接 `:162` 新小节，无孤立残句（v1.3 的 `…同一时刻一致）`）已消失 | fixed |
| M-02 | `pairPending` / `confirmPending` 全文一致 | `:1126` 明写两义（`pairPending` = 配对会话 5 分钟宽限；`confirmPending` = 桌面 pin 的 10s 提交）；`:902` 撤销清理段已从“清 pending”改指 `confirmPending`；`:882`、`:140`、`:1516`、`:1525` 同词 | fixed |
| M-03 | 2.7.1 与 2.4.4 #15 / 2.8.3 一致 | `:1056` 已改为“一致→completed、不一致→offset=0 重传（**本端记账，不推任何迁移**，与 2.4.4 #15、2.8.3 一致）”；`:499` #15 仍为“不触发任何状态迁移、不等应答、无超时”；`:655` 枚举注释仍写 completed = 本文件 SHA 校验通过（2.8.3 唯一完成判据） | fixed |
| L-01 | 2.5.4 图的 L 自指改指本节末段 | `:862` “桌面侧的 pin 落地与回滚规则见**本节末段**”——v1.3 那个“见本节末段（…）”的自指括注已删除，指向不再是循环；规则段实际在 `:880`–`:884`（同节靠后位置，其后还有 `:893` 已知局限、`:895` 六位码两段），故“末段”略偏，记入 O-5 | fixed（附 O-5） |
| L-02 | 2.9.2 “上方”改“下方” | `:1213` “只依赖 Ktor **接口**（见本节下方‘传输抽象’）”，传输抽象接口块在 `:1217` 下方 | fixed |

## 四、回归抽查（v1.4 实测）

| 项 | 结果 |
| --- | --- |
| 代码围栏 | 36 行 = **18 对**，配平 |
| Mermaid 块 | **5** 块（2.5.4 / 2.6.1 / 2.7.1 / 2.8.2 / 2.8.3） |
| 表格 pipe 一致性 | 每组表头/分隔/数据行 pipe 计数一致，**0 例外** |
| 标题跳级 | **0** |
| 禁用串 | `9C8D729A`、`75a2a40a`、`159,246`、待定、TODO、TBD、ACSL 均 **0**；乱码串 **0** |
| 台账条数 | ADF **29** + NR **22** + P/M/L **7** = **58** |
| v0.x 版本引用 | 仅 v0.1/v0.7/v0.8/v0.9，无中途版本残留 |
| 基线 sha | `741F62A0` 出现于 `:11`、`:125`、`:148`、`:1487`、`:1571`（5 处仍在） |
| C4/C5 数值 | `:67`、`:255`、`:1561` 仍为 RSS ≤220MB / 安装 ≤120MB，未漂移 |
| 与 DOC-00 冲突 | 无新增：本次 7 处改动均为措辞/命名/统计/附录常量，未触碰权限清单、体积约束、错误码数量（28）、端口与分块参数 |

## 五、剩余观察项（非 blocker/high，不妨碍转 Accepted）

- **O-1（low，沿用）**：`:886` 引用“时序第 12 步”，但 2.5.4 用 autonumber 计数时第 10 步才是“手机重连 hello”（`:854`），第 12 步是 `:857 session.ready`。建议改为“时序第 10 步”或直接写“手机重连 hello 的 ack”，避免坐标对不上。
- **O-2（low，新增）**：`:855` 手机收到 `trusted=false` 时没有一句“不等于拒绝、继续发 `session.ready`”；目前只能由 `:857` 的后续消息推断。建议在 `:861` 的 Note 里补半句，消除“手机以为被拒而回退”的误读。
- **O-3（外部依赖，沿用）**：OQ-1 Mermaid 渲染未做（需在 GitHub/GitLab 预览各点一次 5 图）；OQ-3 DOC-00 头部版本行仍写 v0.1（`741F62A0` 实测为 v0.9）。二者均不改变本文协议内容，属发布前动作。
- **O-4（口径，沿用）**：DOC-00 无 §3.5（模块章仅 3.1–3.4）、“28 条 checklist”实为 28 条错误码、`scripts/e2e/` 无 `protocol-section-test.sh`——派发口径偏差，非 ADR-02 缺陷，已在 `02r3` 说明。
- **O-5（low，新增）**：`:862` 的“见本节末段”定位略偏——规则段在 `:880`（**pin 落地与回滚（NR-04）**），其后还有 `:893` 已知局限、`:895` 六位码两个不相干段落。建议改成“见本节『pin 落地与回滚（NR-04）』段”，比“末段”稳定。

## 六、转 Accepted 前置

1. ~~P-01~~、~~P-02~~ 已修（本报告一、二节逐字核对）。
2. ~~M-01、M-02、M-03、L-01、L-02~~ 已修（第三节）。
3. 回归抽查全绿（第四节）。
4. 仅剩外部依赖：OQ-1（渲染验证）、OQ-3（DOC-00 头部版本行）。可在 Accepted 记录里以“见 5.1 OQ-1/OQ-3”标注，不阻塞状态变更。

**判定：v1.4 转 Accepted 的前置已清，可提交 Accepted；仅剩 OQ-1/OQ-3 外部依赖。**
