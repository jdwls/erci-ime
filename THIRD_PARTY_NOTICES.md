# 第三方组件与数据声明

## 白霜拼音词库（rime-frost）

- 项目：白霜拼音 / Rime Frost — <https://github.com/gaboolic/rime-frost>
- 作者与维护者：gaboolic 及 rime-frost / 雾凇拼音等上游贡献者；完整来源与致谢见上游 README。
- 本次固定版本：提交 `ade959e0964b620c6dadbb90625af899199321c1`（2026-12-26）。
- 许可证：GNU General Public License v3.0（GPL-3.0）。完整许可全文在 [`LICENSE`](LICENSE) 与 [`licenses/GPL-3.0.txt`](licenses/GPL-3.0.txt)，上游原文来自该固定提交的 `LICENSE` 文件。
- 使用方式：本仓库的 `data-pipeline/build_lexicon_frost.py` 将随包白霜核心四表转换为 `ERCI v1` 派生词典 `app-mobile/src/main/assets/lexicon.bin`，并从该派生词典重建 `app-mobile/src/main/assets/associations.bin`。转换器的源代码、固定上游提交与输入摘要均在 `data-pipeline/` 中公开。
- 适用的上游声明：白霜在雾凇拼音词库与配置基础上重制词频，使用高质量语料统计；上游 README 还致谢 jieba、pypinyin、MNBVC、kenlm 等。上游的原始词库/语料权利与许可归各自权利人；本仓库只分发按 GPL-3.0 接收的白霜固定快照所转换的派生数据，并保留上游 LICENSE。
- 无担保：本派生词典按 GPL-3.0 以“现状”提供，不附带任何明示或默示担保；词频准确性、完整性或特定用途适用性未由上游或本项目额外保证。

## M28 语音模型与推理运行时

- **FunASR Paraformer-large 中文 ONNX 量化模型**：ModelScope 模型 `iic/speech_paraformer-large_asr_nat-zh-cn-16k-common-vocab8404-onnx`，模型卡声明 Apache License 2.0。上游固定主分支量化权重 `model_quant.onnx` SHA-256 `c3a06538f867c8e3d9bb9c9e1b44b126a50d732862f6c428b1b5896ee9be65c5`。`data-pipeline/build_paraformer_onnx.py` 只追加 sherpa 兼容元数据、不改权重；发布归档是该派生模型的 ONNX Runtime 1.17.1 ORT 封装及词表，归档摘要/文件摘要与 M28 验收记录、应用清单一致。权重与上游模型名称的权利归各自权利人；本项目不宣称拥有模型权重。
- **ONNX Runtime 1.17.1（MIT）**：<https://github.com/microsoft/onnxruntime>。本项目用用户提供的官方 v1.17.1源码按 Paraformer/VAD算子清单自编译两个 ABI 的裁剪 `libonnxruntime.so`；未改运行时源码，运行时许可见上游 LICENSE。`data-pipeline/asr/paraformer_zh_int8.required_operators.config` 为算子裁剪输入。
- **sherpa-onnx（Apache-2.0）**：<https://github.com/k2-fsa/sherpa-onnx>。沿用既有预编译 JNI 库与本项目随仓库的 Kotlin 包装；M28 仅调整 Kotlin 侧 Paraformer 配置与 VAD/模型格式。
- **Silero VAD（MIT／模型卡另述）**：<https://github.com/snakers4/silero-vad>。既有 `silero_vad.onnx` 转为 ORT 格式随包，名称/模型权重权利归上游；VAD 只检测语音端点。具体版本和原始摘要沿用历史 M3记录。
- 上述第三方商标、模型权重与运行时许可不改变本项目分发组合整体 GPL-3.0 的兼容性；再分发调试归档须保留本声明与相应上游许可/来源。

自 M26 起，分发本项目的 Android 安装包及其他包含上述派生词典的组合按 **GPL-3.0** 提供。你可以按 GPL-3.0 的条款使用、研究、修改和再分发；再分发时须保留许可与来源，并提供对应源码。仓库不包含白霜的可选细胞词库原始大表，它们仍可直接从上述上游固定版本获取（同样受上游许可约束）。历史 M1–M25 的原始数据构建脚本/文档只用于追溯，不改变当前 APK 的数据来源。
