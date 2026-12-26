# data-pipeline：M1 词典构建

把 jieba 词频 + 拼音数据编译成 `app-mobile/src/main/assets/lexicon.bin`（格式见
`docs/m1/00-M1接口与词典格式.md` 第 3 节）。

## 数据源（全部 MIT 许可，均已预下载，脚本运行期不联网）

| 文件（`data-pipeline/raw/`） | 用途 | 来源 | 版本 / 快照 | 字节 | SHA256 |
| --- | --- | --- | --- | --- | --- |
| `dict.txt` | 词表 + 词频 | https://github.com/fxsjy/jieba（`jieba/dict.txt`） | master 分支，下载于 2026-12-13 | 5,071,852 | `7197c3211ddd98962b036cdf40324d1ea2bfaa12bd028e68faa70111a88e12a8` |
| `phrase_pinyin.txt` | 词组拼音（多音字按词正确） | https://github.com/mozillazg/phrase-pinyin-data（`pinyin.txt`） | v0.20.1（文件头 `# version: 0.20.1`） | 1,257,452 | `8dc18f4d07772759d8a96ca3a0882d5aa8b5db012fe654c71ed5e48a6a457aa8` |
| `pinyin_data.txt` | 单字拼音（词组缺词时逐字回退，多读音取首读音） | https://github.com/mozillazg/pinyin-data（`pinyin.txt`） | v0.16.1（文件头 `# version: 0.16.1`） | 985,560 | `57f110a03bf8f67a445fc3be2f61dad87bef172f2e9a73ebc3519a2e938d6d0f` |

下载命令（已执行过则跳过）：

```powershell
$raw = 'data-pipeline\raw'
New-Item -ItemType Directory -Force $raw | Out-Null
Invoke-WebRequest 'https://raw.githubusercontent.com/fxsjy/jieba/master/jieba/dict.txt' -OutFile "$raw\dict.txt"
Invoke-WebRequest 'https://raw.githubusercontent.com/mozillazg/phrase-pinyin-data/master/pinyin.txt' -OutFile "$raw\phrase_pinyin.txt"
Invoke-WebRequest 'https://raw.githubusercontent.com/mozillazg/pinyin-data/master/pinyin.txt' -OutFile "$raw\pinyin_data.txt"
# 若 GitHub raw 超时：curl.exe -L --retry 3 <url> -o <file>
```

**`raw/` 不入库**：约 7.3 MB 的第三方原始数据不提交版本库，仓库只保留构建产物
`app-mobile/src/main/assets/lexicon.bin`。根 `.gitignore` 目前没有这条规则（本任务无权改动根
`.gitignore`），建议维护者在根 `.gitignore` 追加一行 `data-pipeline/raw/`；在此之前请勿
`git add data-pipeline/raw`。

## 再生成

```powershell
$env:PYTHONUTF8=1
& 'C:\Users\Adminss\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe' 'data-pipeline\build_lexicon.py'
& 'C:\Users\Adminss\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe' 'data-pipeline\verify_lexicon.py'
```

`build_lexicon.py` 支持 `--limit`（默认 200000）、`--single-cap`（默认 8000）、`--out`、`--raw-dir`。
构建是确定性的：重复运行字节完全一致（选词键 `(-freq, word)`、落盘键 `(pinyin, -freq, word)` 均为全序）。

## 当前产物（2026-12-13）

- 路径：`app-mobile/src/main/assets/lexicon.bin`
- 条目数 **200,000**；文件 **4,516,374 字节（4.31 MB）**，远低于 8 MB 上限
- SHA256：`0ba087f5905e5f3606d7c96b41d1f6e1513f0c819184fff8c13786d22e9e7f86`（连续两次构建一致）
- 字数分布：1 字 7,999 / 2 字 80,742 / 3 字 69,925 / 4 字 41,334
- 单字词配额 8,000 已用满（最小入选词频 15，单字表共 11,580 条，只保留高频 8,000 条）
- 拼音来源：词组表命中 **31,185** 条，逐字回退 **168,815** 条
- 构建耗时约 3–4.5 s（Python 3.12）

## 构建规则

1. 词长 1–4 且全部为 CJK 统一表意文字（U+4E00–U+9FFF）；同词取最高频。
2. 拼音去声调、只留 a-z；`ü/ǖǘǚǜ` → `v`（`女` = `nv`、`绿` = `lv`）。无法映射的跳过。
3. 拼音优先取词组表（音节数须与字数一致，否则视为缺词）；缺词逐字回退单字表首读音。
4. 选词按词频降序、同频按词升序取 200,000 条，其中单字词最多 8,000 条。
5. 记录按 `pinyin` 升序 → `freq` 降序 → `word` 升序；小端；magic `ERCI`、version 1。

## 已知质量问题

- **逐字回退的多音字风险**：200,000 条中 168,815 条不是词组表直出，其中 72.1%
  含至少一个多音字；回退只取单字表首读音，词级多音字可能选错。抽样 30 个二字回退词，
  字母层面大多正确（去声调后不少多音字读音合并，如 `斗` 均为 `dou`），但存在真错例，
  如 `热轧` 生成 `reya`（应为 `rezha`）。词组表已覆盖大部分高频常用词（`长大`→`zhangda`、
  `行长`→`hangzhang`、`重庆`→`chongqing`）。
- **单字表规模受限**：单字词上限 8,000 条把词频 15 以下的生僻字全部挤出（如 `瓧` 因单字表
  无拼音、`尗` 因频次低而未入选），单字输入覆盖不完整。
- **词组表覆盖率有限**：`phrase-pinyin-data` 共 47,152 条词组，但其中仅 31,185 条落在本次
  20 万高频词内（该表以四字成语为主，而高频词以二三字词为主）。
- **无语气词/儿化特殊处理**：`儿` 统一记 `er`（`女儿` = `nver`），未区分儿化韵。
