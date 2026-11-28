# 本地构建 Android APK（Windows）
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File scripts\build-local.ps1
#   powershell -ExecutionPolicy Bypass -File scripts\build-local.ps1 -Release
#
# 工具链查找顺序：
#   1) 环境变量 ANDROID_HOME / ANDROID_SDK_ROOT 指向的 SDK
#   2) 仓库同级的 .toolchain\android-sdk（本项目就是这么装的，见 README「本地构建」）
#
# Gradle 优先用 .toolchain\gradle-8.7\bin\gradle.bat（国内网络下 services.gradle.org 常常不通），
# 没有才退回仓库自带的 gradlew.bat。

param(
    [string]$Toolchain = "",
    [switch]$Release
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

if (-not $Toolchain) {
    $candidate = Join-Path (Split-Path -Parent $root) ".toolchain"
    if (Test-Path $candidate) { $Toolchain = $candidate }
}

$sdk = $env:ANDROID_HOME
if (-not $sdk -and $Toolchain) {
    $candidateSdk = Join-Path $Toolchain "android-sdk"
    if (Test-Path $candidateSdk) { $sdk = $candidateSdk }
}
if (-not $sdk) {
    Write-Error "找不到 Android SDK：请设置 ANDROID_HOME，或把 SDK 放到 $(Join-Path (Split-Path -Parent $root) '.toolchain\android-sdk')"
}
if (-not (Test-Path (Join-Path $sdk "platforms\android-34"))) {
    Write-Error "SDK 里没有 android-34，请先执行 sdkmanager `"platforms;android-34`" `"build-tools;34.0.0`""
}

$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$sdkForward = $sdk -replace '\\', '/'
"sdk.dir=$sdkForward" | Set-Content -Path (Join-Path $root "local.properties") -Encoding ascii

$gradleCmd = $null
if ($Toolchain) {
    $localGradle = Join-Path $Toolchain "gradle-8.7\bin\gradle.bat"
    if (Test-Path $localGradle) { $gradleCmd = $localGradle }
}
if (-not $gradleCmd) {
    $wrapper = Join-Path $root "gradlew.bat"
    if (Test-Path $wrapper) { $gradleCmd = $wrapper }
}
if (-not $gradleCmd) {
    Write-Error "既没有 .toolchain\gradle-8.7，也没有 gradlew.bat"
}

$task = if ($Release) { ":app:assembleRelease" } else { ":app:assembleDebug" }
Write-Host "==> SDK    : $sdk"
Write-Host "==> Gradle : $gradleCmd"
Write-Host "==> Task   : $task"

& $gradleCmd $task --no-daemon
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$apk = Get-ChildItem -Path (Join-Path $root "app\build\outputs\apk") -Recurse -Filter *.apk |
    Sort-Object LastWriteTime -Descending | Select-Object -First 1
if ($apk) {
    Write-Host ""
    Write-Host "完成：$($apk.FullName)"
    Write-Host ("大小：{0:N1} MB" -f ($apk.Length / 1MB))
}
