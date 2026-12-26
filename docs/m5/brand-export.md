# M5 品牌图标导出记录（第一阶段：PNG 导出 + Android 矢量 XML 草案）

| 项 | 值 |
| --- | --- |
| 日期 | 2026-12-20 |
| 执行 | m5-brand2（品牌资产子 Agent） |
| 上游 | `docs/m5/00-M5契约与任务拆分.md` §3、`docs/design/00-品牌与UI规范.md`（DS-00 v0.3.2）§2.2–§2.8、§11.3–§11.4、§11.6 |
| 输入原稿 | `assets/logo/erci-logo.svg`（主）、`erci-logo-mono.svg`（单色）、`erci-logo-dark.svg`（深色），均未改动 |
| 写作用域 | 只写 `assets/brand/**`、`docs/m5/brand-export.md`、`tools/m5/brand/**`；**未改** `app-mobile/**`、契约、DOC-10、其它文档或依赖清单 |
| 结论 | **24 个 PNG 全部由 SVG 矢量直出完成**；桌面 ICO 多帧已打包；Android 4 个 XML 草案通过 aapt2 资源编译+链接、pathData 经独立渲染交叉验证；运行时设备渲染待 Lead 集成后实测 |

## 1 栅格化工具探测与选择

### 1.1 探测结果（2026-12-20，本机 Windows + PowerShell 7）

| 工具 | 探测结果 | 说明 |
| --- | --- | --- |
| Inkscape | 未安装 | `where.exe inkscape` 无结果；未下载/安装大型软件 |
| ImageMagick（`magick`/`convert`） | 未安装 | PATH 上的 `convert` 是 `C:\Windows\system32\convert.exe`（NTFS 转换工具），不是 ImageMagick |
| `rsvg-convert` / `resvg` CLI | 未安装 | PATH 无结果 |
| cairosvg / cairocffi / Pycairo | 未装 | 本机 Python 3.11.15 venv 与 3.12.6/uv 解释器均探测不到；未尝试安装 |
| PyQt / QtSvg / fitz / wand / reportlab / skia / svglib | 未装 | 不能用作替代渲染器 |
| Pillow | **可用** 13.0.0（Python 3.11.15） | 用于去 alpha 通道存 RGB、字节拷贝、ICO 打包、像素自检；**Pillow 本身不栅格化 SVG** |
| Node.js / npm | **可用** v22.19.0 / 10.9.3（`F:\code\Environment\Node`） | registry 为 `https://registry.npmmirror.com/` |
| Microsoft Edge | 存在 | **未使用**：DS-00 禁止用浏览器截图充当导出 |
| **@resvg/resvg-js** | **本轮隔离安装，采用** 2.6.2 | 真正的 SVG 矢量栅格化器（原生 Rust 绑定 `resvgjs.win32-x64-msvc.node` 4,518,400 B，MPL-2.0）；仅本机导出工具，不随应用分发 |

### 1.2 为何选 resvg、如何隔离安装

- 先 `npm view @resvg/resvg-js version dist.unpackedSize` 确认包存在且体积小（约 44 KB 元数据，实际解压含原生二进制约 4.5 MB），再装到**系统临时目录** `%TEMP%\erci-resvg`（`package.json` 为 `{"name":"erci-resvg-isolated","private":true}`），使用 `--no-audit --no-fund --ignore-scripts`。项目 `package.json`/锁文件/依赖零改动。
- resvg 直接解析 SVG 的 `path`、`rect`、`circle`、圆角、填充色与抗锯齿，按目标宽度从矢量重新栅格化；**没有**位图放大、也没有浏览器截图。
- 实测：无 `background` 时输出 RGBA、圆角外 alpha=0、墨块边缘中点精确 `(18,51,59,255)`、朱砂点中心精确 `(217,106,80,255)`；带 `background:'#F6F3EC'` 时同一矢量画面在圆角外呈纸白 `(246,243,236,255)`、alpha 全为 255。证明渲染器正确理解了原稿颜色与几何。

重装命令（仅当 `%TEMP%\erci-resvg` 被清理时需要）：

```powershell
$iso = Join-Path $env:TEMP 'erci-resvg'
New-Item -ItemType Directory -Force $iso | Out-Null
& 'F:\code\Environment\Node\npm.cmd' install --prefix $iso --no-audit --no-fund --ignore-scripts @resvg/resvg-js@2.6.2
```

## 2 导出策略（主版本“无透明边”的处理）

| 变体 | 原稿与直出特性 | 本阶段做法 |
| --- | --- | --- |
| 主版本 `erci-logo.svg` | 墨色圆角方形 tile（x0 y0 108×108，rx=24，#12333B）+ 纸白两笔（#F6F3EC）+ 朱砂句点（#D96A50）。整张 SVG 不是全透明底，但圆角矩形之外的四个角在直出时是透明像素 | DS-00 §2.6 脚注与 §11.6 要求主版本 PNG “sRGB、无 ICC、**无透明边**”。因此规范名 `logo_erci_<n>.png` 用 resvg `background:'#F6F3EC'` 在**矢量渲染阶段**铺品牌纸白，再由 Pillow 把 alpha 全 255 的 RGBA 转成 **RGB（无 alpha 通道）** 保存。墨色 tile 的矢量圆角 rx=24 原样保留，四角显示为纸白，圆角比例仍为 24/108；整图不存在任何透明/半透明像素 |
| 主版本附加直出 | 同上原稿，不加 background 直出 RGBA | 另存 `logo_erci_rgba_<n>.png`（6 个）：墨块、颜色、几何与规范名像素级同源，仅圆角外是透明而非纸白。供整合方在需要“透明圆角/自适应裁切”的场景二选一 |
| 单色 `erci-logo-mono.svg` | 透明底，两笔+句点均为单一墨色 #12333B | `logo_erci_mono_<n>.png`：resvg 直出 RGBA，保留透明底与透明圆角，不改色 |
| 深色 `erci-logo-dark.svg` | 纸白 #F6F3EC 圆角 tile + 墨色 #12333B 两笔 + 深朱砂 #B84A34 句点 | `logo_erci_dark_<n>.png`：resvg 直出 RGBA；圆角外透明（DS 仅对“主版本”要求无透明边，深色版是深色界面上的纸白贴片，保留原稿圆角外透明） |
| 桌面临时可选 | 同主版本原稿 | `desktop/erci_<16…256>.png` RGBA 透明圆角直出；`desktop/erci.ico` 用 Pillow 把 7 张对应尺寸的直出 PNG 原样打包为 7 帧（**不缩放**） |

> **配色取舍（请 Lead 知悉）**：主版本规范名四角的“加底”用的是品牌纸白 **#F6F3EC**，不是纯白 #FFFFFF。它让墨色圆角块在浅底上保持原稿的圆角形态且与品牌色一致。若发布渠道硬性要求纯白底，只需把 `export-brand.js` 中主版本的 `background` 改为 `#FFFFFF` 重导，矢量几何与透明度结论不变；本阶段未生成纯白底版本。直出透明圆角版本 `logo_erci_rgba_*.png` 同时提供，可直接作为传统 Android `ic_launcher` 位图或需要透明角的渠道素材。

- 所有 PNG 由 resvg 输出或经 Pillow 仅做“RGBA→RGB 去 alpha 通道”（铺底已在 resvg 内完成）与字节直通拷贝；**没有任何 PNG 是用位图缩放/放大得到的**（ICO 各帧也是独立矢量直出后原样打包）。
- sRGB、无 ICC：全部 PNG 的 PNG 块序列只有 `IHDR, IDAT, IEND`（无 `iCCP`/`sRGB`/`gAMA`/`cHRM`/`cICP` 等）；Pillow `im.info` 均为空、无 ICC。颜色按 sRGB 十六进制定义。PNG 每通道 8 bit。

## 3 文件清单（尺寸 / 字节 / sha256）

以下路径均相对仓库根 `E:\Windows\Desktop\item\Chines IME`。完整校验和另存 `assets/brand/SHA256SUMS.txt`（31 条，不含其自身；已逐条用 Get-FileHash 比对 31/31 一致）。

### 3.1 主图标 · 规范名（不透明 RGB，纸白 #F6F3EC 铺底、墨色圆角 tile rx=24/108 可见）

| 文件 | 像素 / 模式 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/logo_erci_48.png` | 48×48 RGB | 656 | `8a2d359876948088f19a0a0cfa39e48b360f572f71bd8fe88c89347ec8e9bda5` |
| `assets/brand/logo_erci_72.png` | 72×72 RGB | 928 | `42bec67d660cbb47d994802d66254e6bc4616848c508c9d1413bfaadaf01b098` |
| `assets/brand/logo_erci_96.png` | 96×96 RGB | 1195 | `990f5c5988d0480267bd2b34cbde8f5aa4e8bfd1c0883084bff0e85831ea30c0` |
| `assets/brand/logo_erci_144.png` | 144×144 RGB | 1793 | `1c5d1437db5f381c22ede57dc01365011bed23fd275e5b44ad6fda5506ce44fd` |
| `assets/brand/logo_erci_192.png` | 192×192 RGB | 2360 | `aa238309111487a020266fd381639711bd8e42d8bf202417171c506ca5755f99` |
| `assets/brand/logo_erci_512.png` | 512×512 RGB | 6518 | `0ed30e523f7a2174153d2559914823e5e3a2fc9660b5cb729f8f6f500dc41a87` |

### 3.2 主图标 · 附加 RGBA 直出（透明圆角，供需要透明角的整合方）

| 文件 | 像素 / 模式 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/logo_erci_rgba_48.png` | 48×48 RGBA | 713 | `febe44bcfe55f5d82d7c593c2b3b7eee830528146362840844ecf114f16704dd` |
| `assets/brand/logo_erci_rgba_72.png` | 72×72 RGBA | 1113 | `57482d1cba8943ccdeeb98db95323ac6cc969314a8d695c0e694dd3f8792b298` |
| `assets/brand/logo_erci_rgba_96.png` | 96×96 RGBA | 1357 | `462232f9f42bb77818af37b989f7e7c83eec0a34853cf8cc4b82f0e977d24465` |
| `assets/brand/logo_erci_rgba_144.png` | 144×144 RGBA | 2160 | `e155eb099023c45701014342d415ee644e506c375236f8599e5649209a8e6fbf` |
| `assets/brand/logo_erci_rgba_192.png` | 192×192 RGBA | 2697 | `75dff8f409f8c60ba762d9f9b6c3be65f706ada38011a18b5734dc4f00a4197f` |
| `assets/brand/logo_erci_rgba_512.png` | 512×512 RGBA | 7733 | `5ae9bdfe5de58aaddb870733f9f9ca144d2afbb1e03062f96260a6b5fd05c50b` |

### 3.3 单色版（透明底 RGBA，墨色 #12333B）

| 文件 | 像素 / 模式 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/logo_erci_mono_108.png` | 108×108 RGBA | 693 | `539c112088d89ec04c60672ee84abc5fd89fb018ab815f8f2f1e835f00975b02` |
| `assets/brand/logo_erci_mono_192.png` | 192×192 RGBA | 1418 | `fb576f454ac5f517a5441ea83e55fcebaf869a8ba8172dceb24466259f13b585` |
| `assets/brand/logo_erci_mono_512.png` | 512×512 RGBA | 4316 | `d38f10e4148baf9d6fd82ae566db7111b5d04f2ade82933c3edefeae1896c311` |

### 3.4 深色版（RGBA，纸白 #F6F3EC tile + 墨色 #12333B 两笔 + 深朱砂 #B84A34 点）

| 文件 | 像素 / 模式 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/logo_erci_dark_192.png` | 192×192 RGBA | 2737 | `6cf55f1d24493ff58f08d6c944055b644dd6c02a5d3755e79f0f7e4c3c3dea45` |
| `assets/brand/logo_erci_dark_512.png` | 512×512 RGBA | 7811 | `c32c5612e407dc91a3b941ea857f8360976353d07cc872ecb046c24a5b486990` |

### 3.5 SVG 伴生件（DS-00 §2.6 尺寸表里的两个 108 矢量名）

| 文件 | 说明 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/logo_erci_mono_108.svg` | 原稿 `assets/logo/erci-logo-mono.svg` 的逐字节副本（哈希一致） | 869 | `950faff3b606b2c80d27bec6853052386bd58e6e699f6815344036ea81331f74` |
| `assets/brand/logo_erci_fg_108.svg` | 由 mono 原稿程序生成：`<g id="mark">` 的 fill 统一替换为纸白 `#F6F3EC`（深底前景版），标题/desc 相应更新，`title`/`desc` 的 id 与 `aria-labelledby` 同步改为 `erciFgTitle`/`erciFgDesc`；三条图形几何与 mono 完全相同，透明底 | 844 | `71e532f644251fcabbf916f420508f9983add4ab22c9f1f18629c919ccede251` |

原稿只读基线（sha256）：`erci-logo.svg` = `cd9e921855a84ea41bf2e98c73eca1c74a2bc900bbd51e9269eb5adc15f9a5ac`（1232 B）；`erci-logo-mono.svg` = `950faff3b606b2c80d27bec6853052386bd58e6e699f6815344036ea81331f74`（869 B）；`erci-logo-dark.svg` = `b6c4a729765b8cbf4110721da333922e1358f67ff7bc2397a9738a315b66df50`（1102 B）。

### 3.6 桌面图标（可选产物，已生成）

| 文件 | 像素 / 模式 | 字节 | sha256 |
| --- | --- | --- | --- |
| `assets/brand/desktop/erci_16.png` | 16×16 RGBA | 319 | `bcae21847925f4b7902bb3254c2849dfc7d1ce73348314d432e107577f1cc5d6` |
| `assets/brand/desktop/erci_24.png` | 24×24 RGBA | 431 | `bb9b8ca54a03f2b3269390ecd1100430342c4edbd348872787c465ea5d488850` |
| `assets/brand/desktop/erci_32.png` | 32×32 RGBA | 530 | `3ce32f7f33e1f61709ece9420d763e59b8d5b281f24b203eb9773f8651cb5cb6` |
| `assets/brand/desktop/erci_48.png` | 48×48 RGBA | 713 | `febe44bcfe55f5d82d7c593c2b3b7eee830528146362840844ecf114f16704dd` |
| `assets/brand/desktop/erci_64.png` | 64×64 RGBA | 902 | `05501df0b72a8f79ece7ebcaa15531e7af49672e67af36bf69907ee70946b952` |
| `assets/brand/desktop/erci_128.png` | 128×128 RGBA | 1898 | `9de3b11d5d4fcd41eff788d41d8176354b9764ac403c0b64e6638e24ce97da59` |
| `assets/brand/desktop/erci_256.png` | 256×256 RGBA | 3730 | `669681d60561aaf7d97573150712e2a4b54a2fbabd5f38cff469ca2f3f392e` |
| `assets/brand/desktop/erci.ico` | ICO：16/24/32/48/64/128/256 共 7 帧，各帧 32-bit PNG 压缩 | 7941 | `e6939c995561aeaefddacafabbf90158fa3baad206a859faa63acbf79bb8d4de` |

注：`desktop/erci_48.png` 与 `logo_erci_rgba_48.png` 字节相同（同源同参数直出）；其余桌面 PNG 为透明圆角 RGBA 直出，用于 Windows 任务栏/资源管理器。是否在 ErciLink 的打包/窗口图标中采用由 Lead 后续决定，本阶段未改 `app-desktop`。

### 3.7 Android 矢量 XML 草案（4 个，详见 §5）

| 文件（位于 `assets/brand/android/`） | 根元素 | 字节 | sha256 |
| --- | --- | --- | --- |
| `ic_launcher_foreground.xml` | `<vector>` | 1715 | `d9365ed4805673026d01e463a64120a449689c032d1d1bf37116cd9244af9a3c` |
| `ic_launcher_monochrome.xml` | `<vector>` | 1515 | `66da25f94b03cb8ee175e140802a53e429f6f5d09cdcbcddd5ce5a1a6aa28ddc` |
| `ic_launcher.xml` | `<adaptive-icon>` | 800 | `a3c154d7be86a98b600720a62db921e758cbe38d8652dc191d28fdd3dc304759` |
| `colors.xml` | `<resources>` | 481 | `050b71972d4abb5a9657ad0db0b20f9090f4003995e9432451564c1342a0b74d` |

## 4 Pillow 自检结果（`tools/m5/brand/audit_brand.py`）

- 总体：`png_count=24`、`erci.ico` 7 帧、`problems=0`；每个 PNG 的块序列均为 `IHDR, IDAT, IEND`，`pil_info_keys=[]`（无 ICC、无 sRGB/gAMA 块）。原始 JSON 快照见 `tools/m5/brand/audit-report.json`（由 `audit_brand.py --json` 重新生成）。
- 尺寸/模式：见 §3 各表（全部与文件名标称像素一致）。

### 4.1 主版本（6 个 RGB）

- 模式 `RGB`、`alpha=None`（没有 alpha 通道）。四角像素全部精确 `(246,243,236)`（#F6F3EC）；左右边中点 `(18,51,59)`（#12333B）；上边中点 `(246,243,236)`——说明圆角 tile 铺满画布中段、角部为纸白衬底。
- 512 关键像素抽样：tile 内 `(12,54)` = `(18,51,59)`；上笔中心 `(47,44)` = `(246,243,236)`；下笔中心 `(40,64)` = `(246,243,236)`；朱砂点中心 `(76,64)` = `(217,106,80)`；tile 内留白 `(24,30)` = `(18,51,59)`。
- 512 RGB 颜色分布前四：墨 `(18,51,59)` 233,133 px；纸白 `(246,243,236)` 26,064 px；朱砂 `(217,106,80)` 1,694 px；抗锯齿混合 `(75,99,103)` 226 px（其余为过渡色）。48/72/96/144/192/512 六个尺寸在点中心均采样到纯朱砂 `(217,106,80)`；含纯色与抗锯齿过渡在内的唯一 RGB 颜色数随尺寸依次为 32/40/46/49/50/57（尺寸越大过渡越细腻），未出现异常色。
- 结论：主版本为不透明 RGB、无透明边；圆角由矢量 rx=24 铺纸白后形成，肉眼可见圆角（见附件主图预览核对）。

### 4.2 RGBA 产物透明统计（Pillow `getchannel('A').histogram()`）

| 文件 | 模式/尺寸 | alpha=0（全透明） | alpha=255（全不透明） | 1..254（抗锯齿边） | 四角像素 |
| --- | --- | --- | --- | --- | --- |
| `logo_erci_rgba_48.png` | RGBA 48 | 68 | 2171 | 65 | 全部 `(0,0,0,0)` |
| `logo_erci_rgba_72.png` | RGBA 72 | 183 | 4904 | 97 | 全部 `(0,0,0,0)` |
| `logo_erci_rgba_96.png` | RGBA 96 | 328 | 8764 | 124 | 全部 `(0,0,0,0)` |
| `logo_erci_rgba_144.png` | RGBA 144 | 796 | 19755 | 185 | 全部 alpha=0 |
| `logo_erci_rgba_192.png` | RGBA 192 | 1464 | 35172 | 228 | 全部 alpha=0 |
| `logo_erci_rgba_512.png` | RGBA 512 | 10780 | 250713 | 651 | 全部 `(0,0,0,0)` |
| `logo_erci_dark_192.png` | RGBA 192 | 1464 | 35172 | 228 | 全部 alpha=0 |
| `logo_erci_dark_512.png` | RGBA 512 | 10780 | 250713 | 651 | 全部 `(0,0,0,0)` |
| `logo_erci_mono_108.png` | RGBA 108 | 10876 | 744 | 44 | 全部 alpha=0 |
| `logo_erci_mono_192.png` | RGBA 192 | 34369 | 2282 | 213 | 全部 alpha=0 |
| `logo_erci_mono_512.png` | RGBA 512 | 244564 | 16978 | 602 | 全部 `(0,0,0,0)` |
| `desktop/erci_16.png` | RGBA 16 | 4 | 236 | 16 | 透明四角（alpha=0） |
| `desktop/erci_24.png` | RGBA 24 | 12 | 537 | 27 | 同上 |
| `desktop/erci_32.png` | RGBA 32 | 24 | 960 | 40 | 同上 |
| `desktop/erci_48.png` | RGBA 48 | 68 | 2171 | 65 | 同上 |
| `desktop/erci_64.png` | RGBA 64 | 136 | 3876 | 84 | 同上 |
| `desktop/erci_128.png` | RGBA 128 | 623 | 15605 | 156 | 同上 |
| `desktop/erci_256.png` | RGBA 256 | 2620 | 62559 | 357 | 同上 |

RGBA 颜色抽样（512）：`rgba_512` tile `(12,54)=(18,51,59,255)`、圆角外 `(0,0,0,0)`、点中心 `(217,106,80,255)`；`dark_512` tile `(12,54)=(246,243,236,255)`、笔画 `(18,51,59,255)`、点 `(184,74,52,255)`（#B84A34）；`mono_512` 笔画与点 `(18,51,59,255)`、其余透明；单色版 RGB 采样集合仅为墨色 `#12333B` 附近的深青墨系（含少量抗锯齿 RGB 舍入变化，如 `(18,51,60)`，共 19 种 RGB 值、29 种 RGBA），未出现朱砂 `#D96A50`/纸白/纯白等其它色系；单色版 alpha=0 像素多于不透明像素属正常（只有两笔+点有墨）。

### 4.3 桌面 ICO 自检

- 文件头：reserved=0、type=1、count=7；各目录项 width/height = 16/24/32/48/64/128/256（256 按 ICO 规范记 0），bitCount=32，数据均为 PNG 签名开头的帧，各帧字节数之和与文件总量吻合。
- Pillow `Image.open('erci.ico')`：`format=ICO`、默认 `size=(256,256)`、`info['sizes']` 含全部 7 个尺寸。逐帧 `ico.size=(n,n)` 解码后与 `desktop/erci_<n>.png` 对比 RGBA 字节：**7/7 帧差异字节数 = 0**，证明每个 ICO 帧确实是对应尺寸的矢量直出图、不是缩放插值。
- 未在 Windows 资源管理器/任务栏实际替换应用图标观察效果（仅格式与像素自检）。

## 5 Android 矢量 XML 草案：内容、验证与整合注意点

### 5.1 文件与内容

| 草案（`assets/brand/android/`） | 目标整合位置（Lead 操作，本阶段未写） | 内容 |
| --- | --- | --- |
| `ic_launcher_foreground.xml` | `app-mobile/src/main/res/drawable/ic_launcher_foreground.xml` | `<vector>`，`android:width="108dp"`、`android:height="108dp"`、`android:viewportWidth="108"`、`android:viewportHeight="108"`；三条纯填充 path：上笔、下笔（pathData 与 mono 原稿逐字一致）、句点（圆心 76,64 r=5）；三条 `android:fillColor="#F6F3EC"`、`android:fillType="nonZero"`。无底、无渐变、无滤镜、无描边、无 alpha |
| `ic_launcher_monochrome.xml` | `app-mobile/src/main/res/drawable/ic_launcher_monochrome.xml` | `<vector>` 同上 108 尺寸；三条 path 的几何与前景层**逐字相同**；三条 `android:fillColor="#FFFFFF"` 不透明，供系统按 alpha 形状 tint。无品牌色、无渐变/滤镜/描边 |
| `ic_launcher.xml` | `app-mobile/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` | `<adaptive-icon>`：`<background android:drawable="@color/erci_brand_ink"/>`、`<foreground android:drawable="@drawable/ic_launcher_foreground"/>`、`<monochrome android:drawable="@drawable/ic_launcher_monochrome"/>` |
| `colors.xml` | 并入 `app-mobile/src/main/res/values/colors.xml`（当前工程尚无该文件，可新建；若主题任务已建同名文件则只合并 `<color>`） | `<resources><color name="erci_brand_ink">#12333B</color></resources>`；只含这一项，避免与主题 token 冲突 |

几何取自 `erci-logo-mono.svg`（viewBox 0 0 108 108，1 单位 = 1dp，无需坐标换算）：

- 上笔：x32..62、y39..49，圆角 r=2.5；下笔：x27..67、y59..69，圆角 r=2.5；句点：圆心 (76,64)、r=5。
- 整体包围盒 x27..81、y39..69（宽 54、高 30），中心 **x=54、y=54**，与 108×108 画布同心居中。把句点从 `<circle>` 改写为等价的 VectorDrawable 路径 `M71 64 A5 5 0 1 1 81 64 A5 5 0 1 1 71 64 Z`（两段 180° 圆弧闭合为整圆）。
- 安全区核对：把前景矢量在 512×512 栅格化后取所有非背景像素，换算回 dp 的包围盒约 x27.0..81.0、y39.0..69.0，中心 (54.0,54.0)；**距画布中心 (54,54) 的最大半径约 30.05dp**（出现在下笔左端圆角），小于 66dp 安全圆半径 33dp，余量约 2.95dp。图形完全落在 66×66 安全区内，即使启动器施加圆形/圆角方形/水滴等遮罩也不会裁到笔画与句点。

### 5.2 前景与单色层的颜色决策（重要）

- **前景层用纸白 `#F6F3EC`，不是墨色 `#12333B`**。依据：DS-00 §2.5 mono 变体 desc 原文“深底使用时把 fill 统一替换为 #F6F3EC”；§2.7 自适应图标背景层是纯色 `#12333B`，若前景沿用 mono 的墨色 fill 会与背景同色而完全不可见。`logo_erci_fg_108.svg` 与本草案一致采用纸白前景。这保持了“按 mono 版轮廓、单一前景色、不含底色/圆角 tile”的要求，只按深底规则换色。
- **单色层用全白 `#FFFFFF`**：平台只取其不透明像素构成的 alpha 蒙版并用主题色着色，白/黑均可；选白避免任何被误读为品牌色的可能。API 33+ 才读取 `<monochrome>`，API 26–32 的 `AdaptiveIconDrawable` 忽略该未知子标签；因此同一份放在 `mipmap-anydpi-v26` 的 XML 兼容全范围。
- 本草案的自适应前景是**单色纸白**：句点与两笔同色，不出现朱砂点——这是 DS-00 §2.7 “前景层使用 mono 版轮廓”的结果。若 Lead 希望随系统主题图标以外还想在主屏保留朱砂句读，应另设一个彩色 foreground 资产（两笔 #F6F3EC + 句点 #D96A50，背景 #12333B），属对规范的新增决策，本阶段未擅自加入。

### 5.3 可编译性与几何交叉验证

1. **aapt2 资源编译 + 链接（脚本 `tools/m5/brand/verify-android-xml.ps1`，已实测 PASS）**：把 4 个 XML 按资源目录约定拷入 `%TEMP%\erci-brand-aapt2\res`，用一份测试 manifest（`android:icon="@mipmap/ic_launcher"`、`android:roundIcon="@mipmap/ic_launcher"`）执行
   `F:\code\Environment\Abdroid_sdk\build-tools\35.0.0\aapt2.exe compile --dir res -o compiled.zip` → `exit=0`；
   `aapt2 link -o brandtest.apk --manifest AndroidManifest.xml -I F:\code\Environment\Abdroid_sdk\platforms\android-35\android.jar --min-sdk-version 26 --target-sdk-version 35 compiled.zip` → `exit=0`，`brandtest.apk` = 3840 B。
   `aapt2 dump resources` 输出：`color/erci_brand_ink`(0x7f010000)、`drawable/ic_launcher_foreground`(0x7f020000)、`drawable/ic_launcher_monochrome`(0x7f020001)、`mipmap/ic_launcher` 的 `(anydpi)` 条目 `res/mipmap-anydpi-v26/ic_launcher.xml`；`dump xmltree` 看到 `E: adaptive-icon` 及 `background/foreground/monochrome` 三个子元素与解析后的 `@0x7f…` 引用。**证明：XML 语法、资源引用名、`<monochrome>` 子标签在 compileSdk 35 下可编译链接。**
2. **pathData 几何交叉验证（resvg）**：把草案 `ic_launcher_foreground.xml` 的三条 `android:pathData` 与 `fillColor` 抽成等价 SVG，在本机 resvg 以 512 宽、墨色 #12333B 背景渲染；对照“原 mono SVG 仅把 fill 改成 #F6F3EC、同样墨底”渲染。逐像素 RGBA 差分：**0 个像素不同，各通道最大差 0**，句点采样 `(360,303)` 正确为纸白。说明三条路径（含两条弧拼成的整圆句点）与 Android 可解析的 `H/V/A/Z` 语法在几何上等价无缺。
3. **未做的验证**：没有在模拟器/真机上安装该自适应图标并观察启动器渲染（本阶段不改 `app-mobile`，由 Lead 整合后实测：桌面图标、圆形遮罩、API 33+ 主题图标 tint、`aapt2`/Gradle 资源合并）。因此结论是“资源可编译链接、矢量几何交叉验证通过”，不是“设备显示已验收”。

### 5.4 整合注意点（README for Lead）

- **Manifest 必须加 icon**：本阶段只读核对时，`app-mobile/src/main/AndroidManifest.xml` 的 `<application>` 只有 `allowBackup=false`、`label=@string/app_name`、`supportsRtl=true`，**没有 `android:icon` / `android:roundIcon`**。整合时需加 `android:icon="@mipmap/ic_launcher"`，否则启动器仍显示系统默认安卓机器人，与资源是否合入无关。
- **`android:roundIcon` 可选**：本阶段**没有**产出 `ic_launcher_round` 资源或 `mipmap-anydpi-v26/ic_launcher_round.xml`、也没有产出 DS §2.7 提到的传统 `ic_launcher_round` 48–192 PNG。因此（a）最简做法：不写 `android:roundIcon`（系统对圆形遮罩启动器仍用 `android:icon` 的自适应图标）；（b）若写，可让它也指向 `@mipmap/ic_launcher`（本阶段 aapt2 测试 manifest 正是这样写的且链接通过），或由 Lead 另建 `ic_launcher_round.xml` 指向同一组三层资源后再引用；**不要**指向不存在的 `@mipmap/ic_launcher_round`。
- **传统密度 fallback PNG 不是必需**：`app-mobile/build.gradle.kts` 为 `minSdk=26`、compileSdk/targetSdk=35。`mipmap-anydpi-v26` 自适应图标覆盖所有 API≥26 设备，AAPT 链接已通过，不需要 `mipmap-mdpi…xxxhdpi/ic_launcher.png` 才能在 Android 8+ 上启动；主图标 48/72/96/144/192 PNG 已备好，若 Lead 想额外放 legacy 密度位图或未来降 minSdk，可直接取 `logo_erci_rgba_<n>.png`（透明圆角、传统图标由桌面/启动器自行加圆角，不加圆环）。Google Play 的 512 图标可用 `logo_erci_512.png`（不透明 RGB，纸白圆角衬底）或 `logo_erci_rgba_512.png`（透明圆角），均 sRGB、无 ICC。
- **colors.xml 合并**：本子任务只读核对时（导出阶段 15:3x，并行主题任务正在改 `app-mobile/src/main/res`，当时新增了 `drawable/ic_settings.xml`），`res/values/` 下只有 `strings.xml`，尚没有 `values/colors.xml`，可新建；整合时以实际文件为准——若并行主题任务或整合步骤已创建同名文件，请只并入 `<color name="erci_brand_ink">#12333B</color>` 一行，不要整文件覆盖。`erci_brand_ink` 也可能被主题 token 引用，保留同名同值即可（只并入时不影响已存在的其它 color）。
- 资源文件名须保持：`drawable/ic_launcher_foreground.xml`、`drawable/ic_launcher_monochrome.xml`、`mipmap-anydpi-v26/ic_launcher.xml`；本阶段写的是 `assets/brand/android/` 草案，不会自动进入构建。
- 建议整合后验证：`.\gradlew.bat :app-mobile:assembleDebug`；`adb install -r app-mobile-debug.apk`；检查桌面图标与设置页入口应用名共用同一图标、长按图标/设置里无崩溃；若模拟器支持，切到单色主题壁纸或 Android 13 主题图标验证 monochrome 层 tint。设备端渲染未由本阶段声称通过。

## 6 可复现脚本与命令

| 脚本（`tools/m5/brand/`） | 作用 |
| --- | --- |
| `export-brand.js` | 主导出：加载 `%TEMP%\erci-resvg` 的 `@resvg/resvg-js`，从 3 个原稿矢量渲染 24 张主/单色/深色/桌面 PNG 到临时目录，生成 2 个 SVG 伴生件，调用 Pillow 收尾后打印清单 |
| `finalize_png.py` | Pillow 收尾：校验主版本铺底版 alpha 全 255 后转存不透明 RGB；拷贝 RGBA/mono/dark/桌面直出 PNG；用 `append_images` 把各尺寸直出帧打包成 `erci.ico`（不使用重采样） |
| `audit_brand.py` | 只读自检：尺寸/模式/PNG 块/ICC/alpha/四角/颜色抽样/ICO 帧/XML 字面量；`--json` 输出完整快照；`--sums` 重写 `assets/brand/SHA256SUMS.txt` |
| `verify-android-xml.ps1` | 用 aapt2 35.0.0 在 `%TEMP%\erci-brand-aapt2` 临时工程编译链接 4 个 XML 草案并断言资源/子标签存在 |
| `audit-report.json` | 上述 `audit_brand.py --json` 的生成快照（非手工维护；可用脚本重建） |

```powershell
# 在仓库根 E:\Windows\Desktop\item\Chines IME 下（已在本次执行并验证）
$env:PYTHONUTF8 = '1'; $env:PYTHONIOENCODING = 'utf-8'
$node = 'F:\code\Environment\Node\node.exe'
$py   = 'C:\Users\Adminss\AppData\Local\hermes\hermes-agent\venv\Scripts\python.exe'

# 1) 导出（依赖：%TEMP%\erci-resvg 内隔离安装的 @resvg/resvg-js 2.6.2；见 §1.2）
& $node tools\m5\brand\export-brand.js
# 2) 自检与校验和
& $py tools\m5\brand\audit_brand.py
& $py tools\m5\brand\audit_brand.py --sums
& $py tools\m5\brand\audit_brand.py --json > tools\m5\brand\audit-report.json
# 3) Android 资源编译链接校验（aapt2 / android.jar 路径可在参数覆盖）
& .\tools\m5\brand\verify-android-xml.ps1
```

- `export-brand.js` 可用环境变量 `RESVG_MODULE` 指向其它 `@resvg/resvg-js` 安装位置、`PYTHON` 指向其它带 Pillow 的 Python；默认值即本机本次使用路径。重跑导出是幂等的（相同结果相同 sha256）；重跑后请执行 `--sums` 刷新校验和（本文件 `docs/m5/brand-export.md` 不在 `assets/brand/SHA256SUMS.txt` 范围内）。
- 本机实测版本：Node v22.19.0、@resvg/resvg-js 2.6.2、Python 3.11.15、Pillow 13.0.0、aapt2 35.0.0（Android SDK build-tools）。

## 7 未生成项与边界（如实声明）

| 项 | 状态与原因 |
| --- | --- |
| Android 运行态图标验收 | **未做**：本阶段禁止改 `app-mobile`，aapt2 编译链接与 resvg 几何交叉验证通过不等于启动器实际渲染通过；待 Lead 集成后实测 |
| 传统 `ic_launcher_round` 48–192 PNG / `ic_launcher_round.xml` | **未生成**：本阶段任务优先主图标、单色、深色与自适应三层；minSdk 26 不需要 legacy fallback；roundIcon 可选且可用同一 `@mipmap/ic_launcher` 指向 |
| 纯白 #FFFFFF 铺底主图标 | **未生成**：规范名主版本用品牌纸白 #F6F3EC 加底；同时提供 RGBA 透明圆角直出。若渠道必须纯白可改 `background` 重导 |
| Android mipmap 密度目录 PNG fallback | **未生成**（非必需，minSdk 26）；已有主尺寸 PNG 可派生 |
| 启动图 1080×2400、商店截图 1080×1920×6、商店备用 432 `logo_erci_512@2x.png` | **未生成**：属可选/后续发布素材，不在本阶段强制范围；没有用浏览器截图或伪截图冒充 |
| ErciLink 桌面应用实际替换图标/任务栏显示 | **未做**：本阶段只产出 `assets/brand/desktop/**`；未改 `app-desktop` 打包配置，ICO 仅做格式/像素自检 |
| 其它文档、契约、DOC-10、`app-mobile`、依赖清单 | **未改**：按 Lead 指定第一阶段写作用域执行 |
