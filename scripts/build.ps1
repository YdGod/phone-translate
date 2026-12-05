param(
    [string[]]$Tasks = @('testDebugUnitTest', 'lintDebug', 'assembleDebug')
)
$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$previousDirectory = Get-Location
$names = @('JAVA_HOME', 'ANDROID_HOME', 'ANDROID_USER_HOME', 'GRADLE_USER_HOME')
$savedEnvironment = @{}
foreach ($name in $names) { $savedEnvironment[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    Set-Location -LiteralPath $projectRoot
    $portableJava = Get-ChildItem -LiteralPath (Join-Path $projectRoot '.tools\jdk') -Directory -ErrorAction SilentlyContinue | Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\java.exe') } | Select-Object -First 1
    if ($portableJava) { $env:JAVA_HOME = $portableJava.FullName }
    if (-not $env:JAVA_HOME -or -not (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) { throw 'Install JDK 17 and set JAVA_HOME, or place a portable JDK in .tools\jdk.' }
    $portableSdk = Join-Path $projectRoot '.tools\android-sdk'
    if (Test-Path -LiteralPath $portableSdk) { $env:ANDROID_HOME = $portableSdk }
    if (-not $env:ANDROID_HOME -or -not (Test-Path -LiteralPath $env:ANDROID_HOME)) { throw 'Install Android SDK 35 and set ANDROID_HOME.' }
    $env:GRADLE_USER_HOME = Join-Path $projectRoot '.gradle-cache'
    $env:ANDROID_USER_HOME = Join-Path $projectRoot '.tools\android-user'
    New-Item -ItemType Directory -Force -Path $env:ANDROID_USER_HOME | Out-Null
    $debugKeystore = Join-Path $projectRoot '.tools\debug.keystore'
    if (-not (Test-Path -LiteralPath $debugKeystore)) {
        & (Join-Path $env:JAVA_HOME 'bin\keytool.exe') -genkeypair -keystore $debugKeystore -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=Android Debug,O=Android,C=US'
        if ($LASTEXITCODE -ne 0) { throw 'Could not create the local debug signing key.' }
    }
    & (Join-Path $projectRoot 'gradlew.bat') @Tasks --no-daemon --console=plain '-Pkotlin.compiler.execution.strategy=in-process'
    $buildExit = $LASTEXITCODE
    if ($buildExit -ne 0) { throw "Gradle failed with exit code $buildExit" }
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $savedEnvironment[$name], 'Process') }
    Set-Location -LiteralPath $previousDirectory.Path
}
