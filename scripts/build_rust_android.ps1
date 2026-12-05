<#
  Cross-compile OneTV's unified Rust Native Core (`libonetv_dovi.so`)
  for both 32-bit `armeabi-v7a` and 64-bit `arm64-v8a` Android TV boxes
  directly into `app/src/main/jniLibs` using Android NDK Clang (no cargo-ndk needed).
#>

$ErrorActionPreference = "Stop"
$env:PATH = "$env:USERPROFILE\.cargo\bin;$env:PATH"

function Resolve-AndroidSdkDir {
    if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) { return $env:ANDROID_HOME }
    if ($env:ANDROID_SDK_ROOT -and (Test-Path $env:ANDROID_SDK_ROOT)) { return $env:ANDROID_SDK_ROOT }
    $localProps = Join-Path $PSScriptRoot "..\local.properties"
    if (Test-Path $localProps) {
        $line = Get-Content $localProps | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
        if ($line) {
            $raw = ($line -replace '^\s*sdk\.dir\s*=\s*', '').Trim()
            $unescaped = $raw -replace '\\\\', '\' -replace '\\:', ':'
            if (Test-Path $unescaped) { return $unescaped }
        }
    }
    foreach ($fallback in @("$env:LOCALAPPDATA\Android\Sdk", "D:\Android\Sdk")) {
        if ($fallback -and (Test-Path $fallback)) { return $fallback }
    }
    throw "Android SDK not found. Set ANDROID_HOME / ANDROID_SDK_ROOT or configure local.properties."
}

$sdkDir = Resolve-AndroidSdkDir
$ndkRoot = Get-ChildItem "$sdkDir\ndk" -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
if (-not $ndkRoot) {
    Write-Error "Android NDK not found under $sdkDir\ndk."
}

$llvmBin = Join-Path $ndkRoot.FullName "toolchains\llvm\prebuilt\windows-x86_64\bin"
$arm64Linker = Join-Path $llvmBin "aarch64-linux-android26-clang.cmd"
$armv7Linker = Join-Path $llvmBin "armv7a-linux-androideabi26-clang.cmd"
$llvmAr = Join-Path $llvmBin "llvm-ar.exe"

if (-not (Test-Path $arm64Linker)) { Write-Error "Missing linker: $arm64Linker" }
if (-not (Test-Path $armv7Linker)) { Write-Error "Missing linker: $armv7Linker" }

Write-Host "Using SDK: $sdkDir | NDK: $($ndkRoot.FullName)" -ForegroundColor Cyan

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $arm64Linker
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_AR = $llvmAr
# Enable 16KB ELF LOAD segment alignment for Android 15/16+ arm64 devices
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = "-C link-arg=-Wl,-z,max-page-size=16384"
$env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER = $armv7Linker
$env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_AR = $llvmAr

Push-Location "$PSScriptRoot\..\rust_core"
try {
    Write-Host "Running Rust unit tests..." -ForegroundColor Cyan
    & cargo test
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host "Building arm64-v8a (aarch64-linux-android)..." -ForegroundColor Yellow
    & cargo build --release --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    Write-Host "Building armeabi-v7a (armv7-linux-androideabi)..." -ForegroundColor Yellow
    & cargo build --release --target armv7-linux-androideabi
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    $jniArm64 = Join-Path $PSScriptRoot "..\app\src\main\jniLibs\arm64-v8a"
    $jniArmv7 = Join-Path $PSScriptRoot "..\app\src\main\jniLibs\armeabi-v7a"
    New-Item -ItemType Directory -Force -Path $jniArm64, $jniArmv7 | Out-Null

    Copy-Item -Force "target\aarch64-linux-android\release\libonetv_dovi.so" (Join-Path $jniArm64 "libonetv_dovi.so")
    Copy-Item -Force "target\armv7-linux-androideabi\release\libonetv_dovi.so" (Join-Path $jniArmv7 "libonetv_dovi.so")

    Write-Host "`nBuilt native libraries:" -ForegroundColor Green
    Get-Item (Join-Path $jniArm64 "libonetv_dovi.so"), (Join-Path $jniArmv7 "libonetv_dovi.so") |
        Select-Object FullName, @{N='SizeKB';E={[math]::Round($_.Length/1KB,1)}}
} finally {
    Pop-Location
}
