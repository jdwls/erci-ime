# 第三方组件与数据声明

## 白霜拼音词库（rime-frost）

- 项目：白霜拼音 / Rime Frost — <https://github.com/gaboolic/rime-frost>
- 作者与维护者：gaboolic 及 rime-frost / 雾凇拼音等上游贡献者；完整来源与致谢见上游 README。
- 本次固定版本：提交 `ade959e0964b620c6dadbb90625af899199321c1`（2026-12-26）。
- 许可证：GNU General Public License v3.0（GPL-3.0）。完整许可全文在 [`LICENSE`](LICENSE) 与 [`licenses/GPL-3.0.txt`](licenses/GPL-3.0.txt)，上游原文来自该固定提交的 `LICENSE` 文件。
- 使用方式：本仓库的 `data-pipeline/build_lexicon_frost.py` 将随包白霜核心四表转换为 `ERCI v1` 派生词典 `app-mobile/src/main/assets/lexicon.bin`，并从该派生词典重建 `app-mobile/src/main/assets/associations.bin`。转换器的源代码、固定上游提交与输入摘要均在 `data-pipeline/` 中公开。
- 适用的上游声明：白霜在雾凇拼音词库与配置基础上重制词频，使用高质量语料统计；上游 README 还致谢 jieba、pypinyin、MNBVC、kenlm 等。上游的原始词库/语料权利与许可归各自权利人；本仓库只分发按 GPL-3.0 接收的白霜固定快照所转换的派生数据，并保留上游 LICENSE。
- 无担保：本派生词典按 GPL-3.0 以“现状”提供，不附带任何明示或默示担保；词频准确性、完整性或特定用途适用性未由上游或本项目额外保证。

自 M26 起，分发本项目的 Android 安装包及其他包含上述派生词典的组合按 **GPL-3.0** 提供。你可以按 GPL-3.0 的条款使用、研究、修改和再分发；再分发时须保留许可与来源，并提供对应源码。仓库不包含白霜的可选细胞词库原始大表，它们仍可直接从上述上游固定版本获取（同样受上游许可约束）。历史 M1–M25 的原始数据构建脚本/文档只用于追溯，不改变当前 APK 的数据来源。
