# core-engine

Kotlin/JVM 17 词典引擎（无 Android 依赖），实现 M1 的词典加载与前缀候选查询。

- 公开 API：`com.erci.engine.Lexicon`（`load(bytes)` / `load(InputStream)` / `size` / `lookup(prefix, limit)`）与 `com.erci.engine.Entry`；契约见 `docs/m1/00-M1接口与词典格式.md`。
- 二进制格式：`lexicon.bin` = magic "ERCI" + version(u16=1) + count(u32) + 变长记录（小端），由 `data-pipeline/` 生成。
- 解析失败抛 `IllegalArgumentException`，消息带 `lexicon.bin @偏移: 原因`；不读文件路径，只接受 bytes/stream。
- 测试：`:core-engine:test`（JUnit 5）。fixture `src/test/resources/mini.bin` 由 `tools/make_mini_lexicon.py` 确定性生成（99 条 / 1262 字节），可重复生成同样字节。
