# M13 中英文词库数据说明

## 产物

| 资产 | 条目 | 字节 | SHA-256 | 格式 / 长度 |
| --- | ---: | ---: | --- | --- |
| `app-mobile/src/main/assets/lexicon.bin` | 352,405 | 8,360,197 | `6b65033b32ebda7bbc68f9e9ea6bcf576b2bc549c14f3e209c9868e34fea6186` | ERCI v1；拼音 a-z 1..64 字节；词 1..10 个 CJK（U+4E00–U+9FFF）；`(pinyin,-freq,word)` 升序 |
| `app-mobile/src/main/assets/english_lexicon.bin` | 370,721 | 9,220,016 | `1b16f1f6c4d520c8230d5f83628d03140fd6cfd1370eddf1124204de6e8757cf` | ERCI v1；拼写 a-z 小写 2..24 字符，pinyin 字段=拼写；`(spelling,-freq,word)` 升序 |
| `app-mobile/src/main/assets/handwriting_chars.txt` | 1,000 字 | 3,001 | `43ee804e96cb664430bffd323ddbd7f36b1e3236c97224168c6e1f895c7d47d8` | jieba 单字词频前 1000 个不同汉字，供手写模板渲染 |

`Lexicon.kt` 的运行时格式未改（ERCI v1，pinyinLen 1..64）。中文扩库中长拼音（>64 字节）词条若出现会跳过；本次构建实际 `long_pinyin=0`。

## 中文扩库规则与统计

- 构建脚本：`data-pipeline/build_lexicon_m13.py`（复用 `build_lexicon.py` 的 `MAGIC/VERSION/norm_syllable`，不修改旧脚本）。
- 原始数据：`data-pipeline/raw/dict.txt`（jieba，MIT）、`phrase_pinyin.txt`（phrase-pinyin-data，MIT）、`pinyin_data.txt`（pinyin-data，MIT）。SHA-256 沿用 `data-pipeline/README.md` 记录，未改原文件。
- dict 总 349,046 行；可用的 1..10 字 CJK 词 348,811 条（余为非 CJK、超长或无效行）。
- 单字配额 12,000：遍历到 11,580 个单字，其中 1 个没有可映射拼音，实际入库 11,579 个单字（不是 11,580）。
- 词级拼音优先 `phrase_pinyin.txt`，缺词逐字回退 `pinyin_data.txt` 首读音（旧口径的多音字误差仍可能存在）。
- 补入 `phrase_pinyin.txt` 中不在 dict 的 3,595 个 2..10 字词组，`freq=1`，用于保证词组拼音正确并扩大长词覆盖。
- 字数分布：`{1: 11579, 2: 115590, 3: 131857, 4: 85914, 5: 3890, 6: 1783, 7: 1000, 8: 410, 9: 231, 10: 151}`。总 352,405，与 348,811 + 3,595 − 1（缺拼音单字）= 352,405 一致。
- 选词排序 / 落盘确定性，重复构建应字节一致。`verify_lexicon.py` 已验证结构、排序不变量和原有抽查词（银行/重庆/女/绿/中国/你好/旅行/女人）均 OK，`problems=0`。

## 英文词库规则、来源与许可

- 构建脚本：`data-pipeline/build_english_lexicon.py`。
- 高频源：https://cdn.jsdelivr.net/gh/first20hours/google-10000-english@master/google-10000-english.txt （保存为 `data-pipeline/raw-m13/google-10000-english.txt`，75,888 bytes，SHA-256 `9c965d384526facc59260e94f8ccff1582633fa385004abe1455ed457062acbc`）。列表原本按语料频次排序；过滤 `[a-z]{2,24}`、去重后 9,974 条，`freq = 2,000,000 - 原行名次`。
- 扩展源：https://cdn.jsdelivr.net/gh/dwyl/english-words@master/words_alpha.txt （4,234,910 bytes，SHA-256 `3ed0c94610d8bcf7c11bbb49c56aa49c7234d32b66824df91f554169e572da48`）。只收不在高频源的 `[a-z]{2,24}` 词，360,747 条，`freq=1`。合计 370,721 条。
- **许可与使用边界（重要）**：
  - `dwyl/english-words` 是 Unlicense / 公共领域（`raw-m13/english-words-LICENSE.md`，1,212 bytes，SHA-256 `b5065838cbac452dfc855ba6e6e031481ad2c68406f70d21ead9321374653e6c`）。
  - `google-10000-english` 的 `LICENSE.md`（723 bytes，SHA-256 `28a336d4f14838b169fda9c4c26ede12ebe79abee9ae3e890bfa3ade865735c6`，保存为 `raw-m13/google-10000-english-LICENSE.md`）写明：数据源自 Google Web Trillion Word Corpus（LDC），教育及个人/研究用途在 LDC 许可、Norvig 贡献的 MIT 许可及美国合理使用原则下允许；作者不建议未经 Linguistic Data Consortium 授权将其用于商业目的。README 记录该列表源自 Peter Norvig 的 n-gram 编译（Google Trillion Word Corpus，2006 年公开）。
  - 因此本英文词库仅作为原型/研究/评测用途；正式商业发布前必须取得相应授权，或替换为许可清晰的英语词频表。不得把本资产描述为“全部可商用”。
- 英语词表没有做脏词过滤；`words_alpha` 包含生僻/拼写变体，故公共领域补充词均 `freq=1`，不会排到高频常用词前，但输入非常见前缀时可能出现不常见词。候选栏显示数量受 `MAX_CANDIDATES=30`/实际屏幕滚动限制。
- 大小写不在词库：运行时 `InputController.englishCaseLike` 将候选/上屏按 Shift 句首大写或全大写转换，内部前缀查询始终小写。

## 校验命令

```powershell
$py = 'C:\Users\Adminss\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe'
$env:PYTHONUTF8 = '1'; $env:PYTHONIOENCODING = 'utf-8'
& $py data-pipeline\build_english_lexicon.py
& $py data-pipeline\build_lexicon_m13.py
& $py data-pipeline\verify_lexicon.py
& $py data-pipeline\verify_lexicon.py app-mobile\src\main\assets\english_lexicon.bin
```

最终校验输出（节选）：

```text
OK 结构: version=1 count=352405 bytes=8360197 problems=0
OK 排序不变量（pinyin 升序 / freq 降序 / word 升序）
OK 英文词库结构: version=1 count=370721 bytes=9220016 problems=0
comp  company、computer、compare、complete、companies、computers
hel   help、held、helpful、hello、helps、helping
wor   world、work、working、word、works、words
```

`verify_lexicon.py` 原为 M1 的 1..4 字 CJK 校验；M13 已更新为中文 1..10 字并新增英文资产校验（不是放宽运行时格式）。`data-pipeline/raw-m13/` 的 5 个已下载文件及许可位于工作区；其中 0 字节的临时下载失败文件不保留。

原始文件 SHA-256（来自本次下载核对）：

| 文件 | 字节 | SHA-256 |
| --- | ---: | --- |
| `google-10000-english.txt` | 75,888 | `9c965d384526facc59260e94f8ccff1582633fa385004abe1455ed457062acbc` |
| `google-10000-english-README.md` | 4,106 | `38b049c6873690f571a21a1d2b4732115f0b9957d5da725611a6b98cf4c38e88` |
| `google-10000-english-LICENSE.md` | 723 | `28a336d4f14838b169fda9c4c26ede12ebe79abee9ae3e890bfa3ade865735c6` |
| `words_alpha.txt` | 4,234,910 | `3ed0c94610d8bcf7c11bbb49c56aa49c7234d32b66824df91f554169e572da48` |
| `english-words-LICENSE.md` | 1,212 | `b5065838cbac452dfc855ba6e6e031481ad2c68406f70d21ead9321374653e6c` |

## 运行时预览与可见性

- 英文：`LexiconProvider` 在同一个后台线程加载中文后独立 `try/catch` 加载 `english_lexicon.bin`，英文资产缺失只让英文候选为空，不影响中文；`InputController` 英文缓冲走 `suggestEnglish`，候选栏 `CandidateBar` 显示预编辑与候选；无词库命中时保留原样拼写并可由空格上屏。
- 中文：`suggestWords` 先 `Lexicon.lookup(prefix)`，无命中再 `AssociativeSuggester`（旧逻辑保持）；`yisi → 意思、伊斯兰教、一丝…` 已在模拟器实拍。
- 设置页“词库预览”由 `SettingsActivity.buildLexiconPreviewCard` 后台读取两资产，显示真实条目数与前缀样例；读取失败只显示警告，不影响键盘输入。修复过一处 `settings_lexicon_stats` 把带分组字符串传给 `%d` 的 `IllegalFormatConversionException`（改为 `%s`），之后设置页实拍无崩溃。
