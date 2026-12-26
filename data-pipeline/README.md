# data-pipeline：白霜拼音中文词库与本地数据构建

> 当前 APK 的中文词库自 **M26（2026-12-26）** 起为白霜拼音核心表的派生版本，不是下面“历史脚本”的 jieba/THUOCL 产物。迁移范围、实测排名和边界见 [M26 验收记录](../docs/m26/01-M26白霜词库验收记录.md)。

## 当前入口：白霜拼音 → ERCI v1

上游：[`gaboolic/rime-frost`](https://github.com/gaboolic/rime-frost)，**GPL-3.0**。固定快照 `ade959e0964b620c6dadbb90625af899199321c1`（2026-12-26），文件字节、SHA-256、上游 blob SHA-1 全在 [`frost-upstream.json`](frost-upstream.json)。不改引擎格式、不联网构建、不需要 PyYAML。

```powershell
# 可选：重新下载原始表，默认写到 data-pipeline/raw-frost/（已 gitignore），逐文件校验摘要
python data-pipeline/fetch_frost.py

# 转换并替换 Android 词库；只依赖 Python 标准库
python data-pipeline/build_lexicon_frost.py --report build/lexicon-report.json

# 从新 lexicon.bin 重建词语联想（脚本保留历史名字，逻辑按当前词库输入/输出）
python data-pipeline/build_associations_m18.py

# 转换器单测
python -m unittest discover -s data-pipeline/tests -p 'test_build_frost.py' -v
```

随包的 **白霜核心四表**（官方 `rime_frost.dict.yaml` 的主干）：

| 上游相对路径 | 字节 | 作用 |
|---|---:|---|
| `cn_dicts/8105.dict.yaml` | 99,367 | 常用字表 |
| `cn_dicts/base.dict.yaml` | 9,937,947 | 基础词库 |
| `cn_dicts/ext.dict.yaml` | 7,711,375 | 扩展词库 |
| `cn_dicts/others.dict.yaml` | 149,080 | 杂项、补充读音 |

- 上游行格式 `词<TAB>音节 音节…<TAB>权重`；转换时去空格、校验 a-z 小写、保留原权重。仅收汉字及扩展区/兼容区/`〇`；同 `(拼音,词)` 取最大权重，同词多音保留。空权重0条目按上游保留但排最后。标签排序按拼音 ASCII → 权重降序 → 词 UTF-16 编码序，与 Android 二分查找/排序一致。
- 当前结果：**615,840 发音记录 / 613,854 个不同词 / 1,956 个多音词 / 16,746,625 字节**，SHA-256 `93e59ab906ab86b57cf9b7eb2c6a736add2aa07504addb857bb0b77bac7f6b24`。原始三列共615,956行，去重后少116条同键记录。机器可读计数、每表哈希、样例排名在 [`docs/m26/lexicon-build-report.json`](../docs/m26/lexicon-build-report.json)。
- `associations.bin` 当前由新词库生成：146,768 条、2,523,412 字节，SHA-256 `e236dc49cd0214f3bbba0088fd4d6edba2dc8e0e28e01ef8f20577d04dd7d289`。运行时 `LexiconProvider` 对部分高频词有静态精选搭配，优先展示后再补派生结果。
- **未随包**：官方默认清单中其余可选大字表和细胞词库（`cn_dicts_cell/*` 等，原始文本约44 MB）、上游本就注释掉的 `tencent`、以及只作提示注释的 `corrections`（四列，不是查询码表）。所以这是“白霜核心词库”，不是完整的 librime、语言模型或整个 Rime 方案。需要扩表时从固定上游获取原始表并扩展 `CORE_TABLES` 即可；`fetch_frost.py` 只自动下载当前捆绑四表，不承诺其余大文件镜像可达。
- 许可：见 [`THIRD_PARTY_NOTICES.md`](../THIRD_PARTY_NOTICES.md) 与 [`licenses/GPL-3.0.txt`](../licenses/GPL-3.0.txt)。`raw-frost/` 是本地原始下载缓存，被根 `.gitignore` 的 `data-pipeline/raw-*/` 排除。

## 历史构建脚本（M1–M20；不影响当前 APK）

以下文件保留用于审计旧版本的 jieba/THUOCL/新华等数据来源：`build_lexicon.py`、`build_lexicon_m13.py`、`build_lexicon_m17.py`、`build_lexicon_m20.py`、`verify_lexicon.py`。旧文档说过“raw 不入库”，旧脚本的硬编码路径、数据规模/哈希是各历史阶段的值，可能与本机最终文件不同；请勿再直接运行它们覆盖当前白霜资产。

`build_english_lexicon.py` 与 `build_handwriting_chars.py` 产出英文词库与手写字符表，M26 未改动。英文资产仍为370,721条、9,220,016字节；中文主词库的当前唯一权威构建入口是 `build_lexicon_frost.py`。
