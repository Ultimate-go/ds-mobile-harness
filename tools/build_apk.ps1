# Build DS Harness APK without Gradle.
# Uses only: aapt2 (project copy), javac, d8, zipalign, apksigner from local Android SDK.
# Usage: powershell -ExecutionPolicy Bypass -File tools\build_apk.ps1 [-OutDir <dir>]
param(
    [string]$OutDir = ""
)

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent $PSScriptRoot
$app  = Join-Path $root "app"
$main = Join-Path $app "src\main"
$build = Join-Path $root "build_manual"
$gen   = Join-Path $build "gen"
$classes = Join-Path $build "classes"
$dexDir  = Join-Path $build "dex"

# ---- locate SDK ----
$localProps = Get-Content (Join-Path $root "local.properties") -Encoding UTF8
$sdkLine = $localProps | Where-Object { $_ -match '^\s*sdk\.dir\s*=' } | Select-Object -First 1
if (-not $sdkLine) { throw "local.properties: sdk.dir not found" }
$sdk = ($sdkLine -split '=', 2)[1].Trim().Replace('/', '\')
if (-not (Test-Path $sdk)) { throw "SDK not found: $sdk" }

$bt = Join-Path $sdk "build-tools\34.0.0"
$androidJar = Join-Path $sdk "platforms\android-35\android.jar"
if (-not (Test-Path $androidJar)) { throw "android.jar not found: $androidJar" }

$aapt2    = Join-Path $root "tools\aapt2.exe"
# Huorong blocks writes from executables located under the SDK path, so prefer the
# copy kept inside the project (same trick as aapt2).
$zipalignLocal = Join-Path $root "tools\zipalign.exe"
$zipalign = if (Test-Path $zipalignLocal) { $zipalignLocal } else { Join-Path $bt "zipalign.exe" }
$apksigner= Join-Path $bt "apksigner.bat"
$d8       = Join-Path $bt "d8.bat"
$ks       = Join-Path $app "keystore\debug.keystore"

foreach ($f in @($aapt2, $zipalign, $apksigner, $d8, $ks)) {
    if (-not (Test-Path $f)) { throw "missing: $f" }
}

# d8 8.2 crashes on classes produced by very new JDKs, so pin a JDK 11 toolchain.
$jdk = $env:DS_JAVA_HOME
if (-not $jdk -or -not (Test-Path (Join-Path $jdk "bin\javac.exe"))) {
    $candidate = "C:\Program Files\Java\jdk-11.0.11"
    if (Test-Path (Join-Path $candidate "bin\javac.exe")) { $jdk = $candidate }
}
if (-not $jdk) { throw "JDK 11 not found. Set DS_JAVA_HOME to a JDK 11+ (<=17) directory." }
$env:JAVA_HOME = $jdk
$env:PATH = (Join-Path $jdk "bin") + ";" + $env:PATH
$javac = Join-Path $jdk "bin\javac.exe"

# ---- clean ----
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Path $gen, $classes, $dexDir -Force | Out-Null

# ---- 1) compile resources ----
$resZip = Join-Path $build "res.zip"
& $aapt2 compile --dir (Join-Path $main "res") -o $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

# ---- 2) link resources + assets ----
# aapt2 needs a package attribute; AGP derives it from namespace, so inject it here
# instead of touching the gradle manifest.
$manifest = Join-Path $main "AndroidManifest.xml"
$mfText = [System.IO.File]::ReadAllText($manifest, [System.Text.Encoding]::UTF8)
if ($mfText -notmatch 'package\s*=') {
    $mfText = $mfText -replace '<manifest\s+xmlns:android="http://schemas.android.com/apk/res/android"',
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.ds.harness"'
}
$mfOut = Join-Path $build "AndroidManifest.xml"
[System.IO.File]::WriteAllText($mfOut, $mfText, (New-Object System.Text.UTF8Encoding($false)))

$unsigned = Join-Path $build "unsigned.apk"
& $aapt2 link -o $unsigned -I $androidJar --manifest $mfOut `
    -A (Join-Path $main "assets") --java $gen --min-sdk-version 23 --target-sdk-version 35 `
    --version-code 33 --version-name "2.3" $resZip
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# ---- 3) javac ----
$srcFiles = @()
$srcFiles += Get-ChildItem (Join-Path $main "java") -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$srcFiles += Get-ChildItem $gen -Recurse -Filter *.java -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName }
if (-not $srcFiles.Count) { throw "no java sources" }

& $javac --release 11 -encoding UTF-8 -nowarn -cp $androidJar -d $classes @srcFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# ---- 4) dex ----
$classFiles = Get-ChildItem $classes -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $d8 --release --min-api 23 --lib $androidJar --output $dexDir @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# ---- 5) package dex into apk ----
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open($unsigned, 'Update')
$dexFile = Join-Path $dexDir "classes.dex"
$entry = $zip.CreateEntry("classes.dex", [System.IO.Compression.CompressionLevel]::Optimal)
$es = $entry.Open()
$fs = [System.IO.File]::OpenRead($dexFile)
$fs.CopyTo($es)
$fs.Close(); $es.Close(); $zip.Dispose()

# ---- 6) align + sign ----
$aligned = Join-Path $build "aligned.apk"
& $zipalign -f -p 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$final = Join-Path $build "DS-Harness.apk"
# apksigner needs a JDK that can read the PKCS12 keystore (JDK 11 cannot).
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
& $apksigner sign --ks $ks --ks-pass pass:android --key-pass pass:android `
    --ks-key-alias androiddebugkey --out $final $aligned
if ($LASTEXITCODE -ne 0) { throw "apksigner failed" }

& $apksigner verify --print-certs $final | Select-Object -First 2

$size = [math]::Round((Get-Item $final).Length / 1MB, 2)
Write-Host "APK: $final ($size MB)" -ForegroundColor Green

if ($OutDir) {
    if (-not (Test-Path $OutDir)) { New-Item -ItemType Directory -Path $OutDir -Force | Out-Null }
    $copy = Join-Path $OutDir "DS-Harness.apk"
    Copy-Item $final $copy -Force
    Write-Host "Copied to: $copy" -ForegroundColor Green
}

# apksigner writes warnings to stderr; make the script exit cleanly.
exit 0
