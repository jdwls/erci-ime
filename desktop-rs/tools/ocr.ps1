param([Parameter(Mandatory=$true)][string]$InputImage,[Parameter(Mandatory=$true)][string]$OutputText)
$ErrorActionPreference = 'Stop'
# Windows 10/11 built-in OCR (Windows.Media.Ocr), offline. No image leaves the machine and no network/API is used.
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$null = [Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]
$null = [Windows.Storage.Streams.IRandomAccessStream, Windows.Storage.Streams, ContentType=WindowsRuntime]
$null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]
$null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType=WindowsRuntime]
$null = [Windows.Globalization.Language, Windows.Globalization, ContentType=WindowsRuntime]
function Await($operation, [Type]$resultType) {
    $asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
    } | Select-Object -First 1)
    if ($null -eq $asTask) { throw 'WindowsRuntime AsTask not found' }
    $task = $asTask.MakeGenericMethod($resultType).Invoke($null, @($operation))
    $task.Wait(-1) | Out-Null
    return $task.Result
}
$file = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($InputImage)) ([Windows.Storage.StorageFile])
$stream = Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
$decoder = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
$bitmap = Await ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
$language = New-Object Windows.Globalization.Language 'zh-Hans-CN'
$engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($language)
if ($null -eq $engine) { $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages() }
if ($null -eq $engine) { throw 'Windows OCR 没有可用识别语言；请在 Windows 设置安装中文(简体)语言包及OCR组件' }
$result = Await ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
$lines = @($result.Lines | ForEach-Object { $_.Text })
$text = $lines -join "`n"
# Windows OCR 的中文行会在每个汉字之间输出空格；逐字符拼接，去掉汉字之间的普通空格，英文单词/数字间距保留。
$out = ''
for ($i=0; $i -lt $text.Length; $i++) {
    $c = $text[$i]
    if ($c -eq ' ' -and $out.Length -gt 0 -and $i + 1 -lt $text.Length) {
        $pn=[int]$out[$out.Length - 1]; $nn=[int]$text[$i+1]
        $pcjk=(($pn -ge 0x3400 -and $pn -le 0x9FFF) -or ($pn -ge 0xF900 -and $pn -le 0xFAFF))
        $ncjk=(($nn -ge 0x3400 -and $nn -le 0x9FFF) -or ($nn -ge 0xF900 -and $nn -le 0xFAFF))
        if ($pcjk -and $ncjk) { continue }
    }
    $out += $c
}
[IO.File]::WriteAllText($OutputText, $out, [Text.UTF8Encoding]::new($false))
