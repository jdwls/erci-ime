param(
    [string]$CargoBin = 'C:\Users\Adminss\erci-rust-local\cargo\bin',
    [string]$RustupHome = 'C:\Users\Adminss\erci-rust-local\rustup',
    [string]$CargoHome = 'C:\Users\Adminss\erci-rust-local\cargo',
    [string]$Ndk = 'F:\code\Environment\Abdroid_sdk\ndk\28.2.13676358'
)
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..\..')).Path
$manifest = Join-Path $root 'asr\third_party\tinyasr\Cargo.toml'
$cSource = Join-Path $PSScriptRoot 'tinyasr_jni\tinyasr_jni.c'
$include = Join-Path $root 'asr\third_party\tinyasr\include'
$targetDir = Join-Path $root 'build\tinyasr-target'
$toolchain = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$env:RUSTUP_HOME = $RustupHome
$env:CARGO_HOME = $CargoHome
$env:RUSTUP_TOOLCHAIN = 'stable-x86_64-pc-windows-msvc'
$env:PATH = "$CargoBin;$env:PATH"
$env:CARGO_TARGET_DIR = $targetDir
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = Join-Path $toolchain 'aarch64-linux-android26-clang.cmd'
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = Join-Path $toolchain 'x86_64-linux-android26-clang.cmd'
$targets = @(
    @{ Target = 'aarch64-linux-android'; Abi = 'arm64-v8a'; Clang = 'aarch64-linux-android26-clang.cmd' },
    @{ Target = 'x86_64-linux-android'; Abi = 'x86_64'; Clang = 'x86_64-linux-android26-clang.cmd' }
)
foreach ($item in $targets) {
    & (Join-Path $CargoBin 'cargo.exe') build --release --features c-api --manifest-path $manifest --target $item.Target
    if ($LASTEXITCODE -ne 0) { throw "TinyASR build failed: $($item.Target)" }
    $archive = Join-Path $targetDir "$($item.Target)\release\libtinyasr.a"
    $outDir = Join-Path $root "asr\src\main\jniLibs\$($item.Abi)"
    New-Item -ItemType Directory -Path $outDir -Force | Out-Null
    $so = Join-Path $outDir 'libtinyasr_jni.so'
    & cmd.exe /d /s /c "`"$(Join-Path $toolchain $item.Clang)`" -O2 -fPIC -shared -I`"$include`" `"$cSource`" -Wl,--whole-archive `"$archive`" -Wl,--no-whole-archive -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--gc-sections -llog -lm -ldl -o `"$so`""
    if ($LASTEXITCODE -ne 0) { throw "TinyASR JNI link failed: $($item.Abi)" }
    Write-Host "Built $so ($((Get-Item $so).Length) bytes)"
}
