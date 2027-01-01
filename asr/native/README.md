# TinyASR Chinese native bridge

`tinyasr_jni/tinyasr_jni.c` is a small C JNI layer around the official Apache-2.0 Rust tinyasr C API. The exact source snapshot is vendored under `asr/third_party/tinyasr/` (source, headers, LICENSE, README, INTEGRATION and models.json; large model weights are not duplicated there).

## Files

- `asr/src/main/assets/tinyasr/zh.tzf.gz`: official TelegramMessenger/TinyASR Chinese pack, compressed 37,248,428 bytes, SHA-256 `533cd1ccf30fc6f4e0308dfa81f80f0323bacc51a927c1850a24e7a8e176bb59`; unpacked `zh.tzf` is 49,852,403 bytes.
- `asr/src/main/assets/tinyasr/silero_vad.onnx.gz`: official TinyASR VAD, 1,936,861 bytes, SHA-256 `4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13`; unpacked `silero_vad.onnx` is 2,204,103 bytes.
- Android Gradle/AAPT transparently gunzips `.gz` assets and removes the suffix; the APK therefore contains `assets/tinyasr/zh.tzf` and `assets/tinyasr/silero_vad.onnx`. `TinyAsrEngine` copies those logical names to app files with length checks; do not wrap them in `GZIPInputStream` a second time.

## Rebuild native libraries

Requirements used here: Rust stable 1.101, targets `aarch64-linux-android` and `x86_64-linux-android`, Android NDK 28.2 clang wrappers for API 26. `rustup target add aarch64-linux-android x86_64-linux-android`.

```powershell
pwsh -File asr/native/build_tinyasr.ps1
```

The script builds `libtinyasr.a --release --features c-api` and links `libtinyasr_jni.so` with `-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384`. Verified ELF LOAD alignment is `0x4000` (16 KiB). Exported functions are `JNI_OnLoad` and `Java_com_erci_asr_tiny_TinyAsrNative_*` for version/error/create/destroy/newSession/push/finish/freeSession.

## Runtime boundary

- Only the isolated `:asr` process loads these native libraries and models.
- `nativeCreate` returns an opaque model handle; `nativeNewSession` returns an opaque session handle with `lang=zh-Hans` and optional raw text context. `nativePush` copies a bounded float chunk and returns UTF-8 JSON bytes; `nativeFinish` returns final UTF-8 JSON bytes. A session is used only by its recorder thread and freed after it ends.
- `TinyAsrProtocol` renders native words with the official join rule: spaces only when `join=false`; Chinese characters/punctuation carry `join=true` and attach without spaces.
- Host verification (not an Android performance claim): official `zh.wav` from the existing sherpa test assets on Windows 4 threads loaded in 430–668 ms, first non-empty partial at 147–192 ms while feeding faster than realtime, and produced one final commit `开放时间早上9点日下午5点。`. TinyASR dropped a word end (`到`→`日`) and an attempted Chinese context hint did not eliminate it. This is why dictionary corrections are deterministic and opt-in, and why old Paraformer remains available as rollback.

TinyASR is Apache-2.0; license is vendored. The offline Hanzi readings used by the optional dictionary homophone rule were generated at build time from pypinyin 0.56.0 (MIT, license at `core-engine/src/main/resources/pypinyin-LICENSE.txt`); no Python dependency is shipped at runtime.
