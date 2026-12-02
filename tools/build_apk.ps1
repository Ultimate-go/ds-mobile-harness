# Build DS Harness APK without Gradle.
# Uses only: aapt2, javac, d8, zipalign, apksigner from a local Android SDK.
# Usage: powershell -ExecutionPolicy Bypass -File tools\build_apk.ps1 [-OutDir <dir>]
#
# 注意：aapt2 / zipalign 是原生程序，PowerShell 5.1 传中文路径会变成乱码，
# 所以这里先切到项目根目录，再用「相对 ASCII 路径」调用它们。
param(
    [string]$OutDir = ""
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
Push-Location $root
try {

$versionCode = 60
$versionName = "3.2.7"

# ---- locate SDK ----
# Prefer sdk.dir from local.properties; fall back to ANDROID_HOME / ANDROID_SDK_ROOT.
# Java properties escaping (C\:\\Users\\...) is decoded so Windows paths work.
$sdk = ""
if (Test-Path "local.properties") {
    $localProps = Get-Content "local.properties" -Encoding UTF8
    $sdkLine = $localProps | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
    if ($sdkLine) {
        $sdkRaw = ($sdkLine -split '=', 2)[1].Trim()
        $sdk = $sdkRaw.Replace('\:', ':').Replace('\\', '\').Replace('/', '\')
    }
}
if (-not $sdk -or -not (Test-Path $sdk)) {
    foreach ($candidate in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if ($candidate) {
            $c = $candidate.Replace('/', '\')
            if (Test-Path $c) { $sdk = $c; break }
        }
    }
}
if (-not $sdk -or -not (Test-Path $sdk)) {
    throw "Android SDK not found. Set sdk.dir in local.properties or ANDROID_HOME."
}

$bt = Join-Path $sdk "build-tools\34.0.0"
$androidJar = Join-Path $sdk "platforms\android-35\android.jar"
if (-not (Test-Path $androidJar)) { throw "android.jar not found: $androidJar" }

# Prefer project-local copies when present, otherwise use build-tools directly.
$aapt2Local = Join-Path $root "tools\aapt2.exe"
$aapt2Sdk = Join-Path $bt "aapt2.exe"
$aapt2 = if (Test-Path $aapt2Local) { $aapt2Local } else { $aapt2Sdk }
$zipalignLocal = Join-Path $root "tools\zipalign.exe"
$zipalignSdk = Join-Path $bt "zipalign.exe"
$zipalign = if (Test-Path $zipalignLocal) { $zipalignLocal } else { $zipalignSdk }
$apksigner = Join-Path $bt "apksigner.bat"
$d8 = Join-Path $bt "d8.bat"

foreach ($f in @($aapt2, $zipalign, $apksigner, $d8, $androidJar)) {
    if (-not (Test-Path $f)) { throw "missing: $f" }
}

# d8 8.2 处理不了太新的 JDK 产物，固定 JDK 11
$jdk = $env:DS_JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk "bin\javac.exe"))) {
    $candidate = "C:\Program Files\Java\jdk-11.0.11"
    if (Test-Path (Join-Path $candidate "bin\javac.exe")) { $jdk = $candidate }
}
if (-not $jdk) { throw "JDK 11 not found. Set DS_JAVA_HOME to a JDK 11+ (<=17) directory." }
$env:JAVA_HOME = $jdk
$env:PATH = (Join-Path $jdk "bin") + ";" + $env:PATH
$javac = Join-Path $jdk "bin\javac.exe"

# ---- clean generated build directory ----
# Only build_manual under this project root is removed; no personal directories.
$rootFull = [System.IO.Path]::GetFullPath($root)
$buildDir = [System.IO.Path]::GetFullPath((Join-Path $root "build_manual"))
$expectedPrefix = $rootFull + [System.IO.Path]::DirectorySeparatorChar
if (-not $buildDir.StartsWith($expectedPrefix, [System.StringComparison]::OrdinalIgnoreCase)) {
    throw "Refusing to delete build directory outside project root: $buildDir"
}
if ([System.IO.Directory]::Exists($buildDir)) {
    [System.IO.Directory]::Delete($buildDir, $true)
}
New-Item -ItemType Directory -Path "build_manual\gen", "build_manual\classes", "build_manual\dex" -Force | Out-Null

# ---- 1) compile resources ----
& $aapt2 compile --dir "app\src\main\res" -o "build_manual\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

# ---- 2) link resources + assets ----
# aapt2 needs a package attribute; AGP derives it from namespace, so inject it here
# instead of touching the gradle manifest.
$mfText = [System.IO.File]::ReadAllText((Join-Path $root "app\src\main\AndroidManifest.xml"),
    [System.Text.Encoding]::UTF8)
if ($mfText -notmatch 'package\s*=') {
    $mfText = $mfText -replace '<manifest\s+xmlns:android="http://schemas.android.com/apk/res/android"',
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.ds.harness"'
}
[System.IO.File]::WriteAllText((Join-Path $root "build_manual\AndroidManifest.xml"), $mfText,
    (New-Object System.Text.UTF8Encoding($false)))

& $aapt2 link -o "build_manual\unsigned.apk" -I $androidJar --manifest "build_manual\AndroidManifest.xml" `
    -A "app\src\main\assets" --java "build_manual\gen" --min-sdk-version 23 --target-sdk-version 35 `
    --version-code $versionCode --version-name $versionName "build_manual\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# ---- 3) javac ----
$srcFiles = @()
$srcFiles += Get-ChildItem "app\src\main\java" -Recurse -Filter *.java | ForEach-Object { "app\src\main\java\" + $_.FullName.Substring((Join-Path $root "app\src\main\java").Length + 1) }
$srcFiles += Get-ChildItem "build_manual\gen" -Recurse -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object { "build_manual\gen\" + $_.FullName.Substring((Join-Path $root "build_manual\gen").Length + 1) }
if (-not $srcFiles.Count) { throw "no java sources" }

& $javac --release 11 -encoding UTF-8 -nowarn -cp $androidJar -d "build_manual\classes" @srcFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# ---- 4) dex ----
$classFiles = Get-ChildItem "build_manual\classes" -Recurse -Filter *.class | ForEach-Object { "build_manual\classes\" + $_.FullName.Substring((Join-Path $root "build_manual\classes").Length + 1) }
& $d8 --release --min-api 23 --lib $androidJar --output "build_manual\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# ---- 5) package dex into apk ----
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open((Join-Path $root "build_manual\unsigned.apk"), 'Update')
$dexFile = Join-Path $root "build_manual\dex\classes.dex"
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$es = $entry.Open()
$fs = [System.IO.File]::OpenRead($dexFile)
$fs.CopyTo($es)
$fs.Close(); $es.Close(); $zip.Dispose()

# ---- 6) align + sign ----
& $zipalign -f -p 4 "build_manual\unsigned.apk" "build_manual\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$final = "build_manual\DS-Harness.apk"
# apksigner 需要能读 PKCS12 keystore 的 JDK（JDK 11 读不了）
$signJava = $null
try {
    $cands = @(& where.exe java 2>$null)
    foreach ($c in $cands) {
        if ($c -and $c -notmatch 'jdk-11') {
            $signJava = Split-Path (Split-Path $c -Parent) -Parent
            break
        }
    }
} catch {}
if ($signJava) {
    $env:JAVA_HOME = $signJava
    $env:PATH = (Join-Path $signJava "bin") + ";" + $env:PATH
}
& $apksigner sign --ks "app\keystore\debug.keystore" --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias androiddebugkey --out $final "build_manual\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

# 先完整收集输出再截断显示：直接管道到 Select-Object -First 会提前关闭管道，
# 导致 apksigner 被终止并返回非 0 退出码（误判为 verify 失败）。
$verifyOut = & $apksigner verify --print-certs $final
$verifyCode = $LASTEXITCODE
$verifyOut | Select-Object -First 2
if ($verifyCode -ne 0) { throw "apksigner verify failed" }

$size = [math]::Round((Get-Item (Join-Path $root $final)).Length / 1MB, 2)
Write-Host "APK: $(Join-Path $root $final) ($size MB)" -ForegroundColor Green

if ($OutDir) {
    if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
    $copy = Join-Path $OutDir ("DS-Harness-v" + $versionName + ".apk")
    Copy-Item (Join-Path $root $final) $copy -Force
    Write-Host "Copied to: $copy" -ForegroundColor Green
}

} finally {
    Pop-Location
}

# apksigner 会往 stderr 写警告，这里显式正常退出
exit 0
