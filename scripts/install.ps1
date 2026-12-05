param([string]$Serial = '')
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$apk = Join-Path $projectRoot 'app\build\outputs\apk\debug\app-debug.apk'
$adb = Join-Path $projectRoot '.tools\android-sdk\platform-tools\adb.exe'
if (-not (Test-Path -LiteralPath $adb)) {
    if ($env:ANDROID_HOME) { $adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }
    else { $adb = (Get-Command adb -ErrorAction Stop).Source }
}
if (-not (Test-Path -LiteralPath $apk)) { throw 'Debug APK not found. Run scripts\build.ps1 first.' }
if (-not $Serial) {
    $devices = @(& $adb devices | Select-String '^([^\s]+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value })
    if ($devices.Count -ne 1) { throw 'Connect exactly one authorized device, or pass -Serial with a device ID.' }
    $Serial = $devices[0]
}
& $adb -s $Serial install -r $apk
if ($LASTEXITCODE -ne 0) { throw "APK installation failed: $LASTEXITCODE" }
