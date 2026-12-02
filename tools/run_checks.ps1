# 3.1 回归总检查：从工作区根目录运行（脚本内部自行 Push-Location 到根目录）。
# 用法：powershell -ExecutionPolicy Bypass -File tools\run_checks.ps1
#
# 约束：不调用 build_apk.ps1 出包；不写工作区外文件；不修改 app 源码；
#       不回显 local.properties 内容或任何 API Key；不新增外部依赖。
# 输出真实 PASS/FAIL 汇总，任一失败退出码 1。

$ErrorActionPreference = "Continue"
$root = Split-Path -Parent $PSScriptRoot

$script:pass = 0
$script:fail = 0

function Invoke-Step {
    param(
        [string]$Name,
        [string]$Exe,
        [string[]]$Arguments = @()
    )
    Write-Host ("---- " + $Name + " ----")
    $resolved = Get-Command $Exe -ErrorAction SilentlyContinue
    if (-not $resolved) {
        Write-Host ("[FAIL] " + $Name + " : 找不到可执行文件 " + $Exe)
        $script:fail++
        return
    }
    & $Exe @Arguments
    $code = $LASTEXITCODE
    if ($code -eq 0) {
        Write-Host ("[PASS] " + $Name)
        $script:pass++
    } else {
        Write-Host ("[FAIL] " + $Name + " (exit=" + $code + ")")
        $script:fail++
    }
}

$exitCode = 0
Push-Location $root
try {
    Write-Host "==== DS Harness 3.1 回归总检查 ===="

    # ---------- 命令探测（不回显任何密钥/配置内容） ----------
    $nodeExe = "node"
    $pyExe = $null
    $pyPrefix = @()
    if (Get-Command python -ErrorAction SilentlyContinue) {
        $pyExe = "python"
    } elseif (Get-Command py -ErrorAction SilentlyContinue) {
        $pyExe = "py"
        $pyPrefix = @("-3")
    }

    # ---------- 定位 android.jar：local.properties 的 sdk.dir 或 ANDROID_HOME ----------
    $sdk = ""
    if (Test-Path "local.properties") {
        $props = Get-Content "local.properties" -Encoding UTF8
        foreach ($line in $props) {
            if ($line -match '^\s*sdk\.dir\s*=') {
                $raw = ($line -split '=', 2)[1].Trim()
                $sdk = $raw.Replace('\:', ':').Replace('\\', '\').Replace('/', '\')
                break
            }
        }
    }
    if (-not $sdk -or -not (Test-Path -LiteralPath $sdk)) {
        foreach ($cand in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
            if ($cand -and (Test-Path -LiteralPath $cand)) { $sdk = $cand; break }
        }
    }
    $androidJar = $null
    if ($sdk -and (Test-Path -LiteralPath $sdk)) {
        foreach ($plat in @("android-35", "android-34", "android-33", "android-32", "android-31")) {
            $p = Join-Path $sdk ("platforms\" + $plat + "\android.jar")
            if (Test-Path -LiteralPath $p) { $androidJar = $p; break }
        }
        if (-not $androidJar) {
            $platRoot = Join-Path $sdk "platforms"
            foreach ($d in (Get-ChildItem -LiteralPath $platRoot -Directory -ErrorAction SilentlyContinue)) {
                $p = Join-Path $d.FullName "android.jar"
                if (Test-Path -LiteralPath $p) { $androidJar = $p; break }
            }
        }
    }

    # ---------- 定位 JDK 11 的 javac ----------
    $jdk = $null
    if ($env:DS_JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:DS_JAVA_HOME "bin\javac.exe"))) {
        $jdk = $env:DS_JAVA_HOME
    }
    if (-not $jdk) {
        $javaRoot = "C:\Program Files\Java"
        if (Test-Path -LiteralPath $javaRoot) {
            foreach ($d in (Get-ChildItem -LiteralPath $javaRoot -Directory -ErrorAction SilentlyContinue)) {
                if ($d.Name -match '^jdk-?11' -and (Test-Path -LiteralPath (Join-Path $d.FullName "bin\javac.exe"))) {
                    $jdk = $d.FullName
                    break
                }
            }
        }
    }
    if (-not $jdk) {
        # 回退：PATH 中任意 javac（用 --release 11 编译，行为等价）
        $jc = Get-Command javac -ErrorAction SilentlyContinue
        if ($jc) {
            $binDir = Split-Path $jc.Source -Parent
            $jdk = Split-Path $binDir -Parent
        }
    }
    $javac = $null
    $java = $null
    if ($jdk) {
        $candidateJavac = Join-Path $jdk "bin\javac.exe"
        $candidateJava = Join-Path $jdk "bin\java.exe"
        if (Test-Path -LiteralPath $candidateJavac) { $javac = $candidateJavac }
        if (Test-Path -LiteralPath $candidateJava) { $java = $candidateJava }
    }

    $nodeState = "缺失"
    if (Get-Command $nodeExe -ErrorAction SilentlyContinue) { $nodeState = "OK" }
    $pyState = "缺失"
    if ($pyExe) { $pyState = "OK" }
    $javacState = "缺失"
    if ($javac) { $javacState = "OK" }
    $jarState = "缺失"
    if ($androidJar) { $jarState = "OK" }
    Write-Host ("工具链: node=" + $nodeState + ", python=" + $pyState + ", javac=" + $javacState + ", android.jar=" + $jarState)

    # ---------- JS 检查 ----------
    Write-Host ""
    Write-Host "==== JS 检查 ===="
    Invoke-Step "JS/FeatureAuditCheck" $nodeExe @("tools/FeatureAuditCheck.js")
    Invoke-Step "JS/DocTagsUiCheck" $nodeExe @("tools/DocTagsUiCheck.js")
    Invoke-Step "JS/DocShareUiCheck" $nodeExe @("tools/DocShareUiCheck.js")
    Invoke-Step "JS/DocCompareUiCheck" $nodeExe @("tools/DocCompareUiCheck.js")
    Invoke-Step "JS/WebRecoveryUiCheck" $nodeExe @("tools/WebRecoveryUiCheck.js")

    # ---------- Python 检查（先生成 xlsx 样本，供 OfficeCheck 使用） ----------
    Write-Host ""
    Write-Host "==== Python 检查 ===="
    if ($pyExe) {
        Invoke-Step "Python/make_test_xlsx.py" $pyExe (@() + $pyPrefix + @("tools/make_test_xlsx.py"))
        Invoke-Step "Python/check_ui.py" $pyExe (@() + $pyPrefix + @("tools/check_ui.py"))
    } else {
        Write-Host "[FAIL] Python 检查阶段：找不到 python / py"
        $script:fail++
    }

    # ---------- 编译 Java 检查 + 所需源码到 build_manual/desktop_check ----------
    Write-Host ""
    Write-Host "==== Java 编译 ===="
    $checkDir = "build_manual\desktop_check"
    $classes = Join-Path $checkDir "classes"
    $localJar = Join-Path $checkDir "android.jar"
    $javaReady = $false
    if ($javac -and $java -and $androidJar) {
        if (Test-Path -LiteralPath $checkDir) {
            Remove-Item -LiteralPath $checkDir -Recurse -Force -Confirm:$false -ErrorAction SilentlyContinue
        }
        New-Item -ItemType Directory -Path $classes -Force | Out-Null
        Copy-Item -LiteralPath $androidJar -Destination $localJar -Force

        $srcFiles = @()
        foreach ($f in (Get-ChildItem -LiteralPath (Join-Path $root "tools") -Filter *.java -ErrorAction SilentlyContinue)) {
            $srcFiles += ("tools\" + $f.Name)
        }
        $appJavaRoot = Join-Path $root "app\src\main\java"
        foreach ($f in (Get-ChildItem -LiteralPath $appJavaRoot -Recurse -Filter *.java -ErrorAction SilentlyContinue)) {
            # MainActivity 引用 R.mipmap，检查脚本不需要编译它，排除以避免依赖生成资源
            if ($f.Name -eq "MainActivity.java") { continue }
            $rel = $f.FullName.Substring($appJavaRoot.Length + 1)
            $srcFiles += ("app\src\main\java\" + $rel)
        }
        if (Test-Path -LiteralPath (Join-Path $root "build_manual\gen\com\ds\harness\R.java")) {
            $srcFiles += "build_manual\gen\com\ds\harness\R.java"
        }
        if ($srcFiles.Count -eq 0) {
            Write-Host "[FAIL] 编译 Java 检查与源码：没有找到 .java 源文件"
            $script:fail++
        } else {
            & $javac --release 11 -encoding UTF-8 -nowarn -cp $localJar -d $classes @srcFiles
            if ($LASTEXITCODE -eq 0) {
                Write-Host ("[PASS] 编译 Java 检查与源码 (" + $srcFiles.Count + " 个源文件)")
                $script:pass++
                $javaReady = $true
            } else {
                Write-Host ("[FAIL] 编译 Java 检查与源码 (exit=" + $LASTEXITCODE + ")")
                $script:fail++
            }
        }
    } else {
        Write-Host "[FAIL] 编译 Java 检查与源码：前置条件缺失（javac / java / android.jar）"
        $script:fail++
    }

    # ---------- Java 检查 ----------
    Write-Host ""
    Write-Host "==== Java 检查 ===="
    if ($javaReady) {
        $cp = $classes + ";" + $localJar
        Invoke-Step "Java/DocTagsCheck" $java @("-cp", $cp, "com.ds.harness.DocTagsCheck")
        Invoke-Step "Java/DocShareCheck" $java @("-cp", $cp, "com.ds.harness.DocShareCheck")
        Invoke-Step "Java/WebRecoveryStateCheck" $java @("-cp", $cp, "com.ds.harness.WebRecoveryStateCheck")
        Invoke-Step "Java/DocCompareCheck" $java @("-cp", $cp, "com.ds.harness.DocCompareCheck")
        Invoke-Step "Java/DocEngineCheck" $java @("-cp", $cp, "com.ds.harness.DocEngineCheck")
        Invoke-Step "Java/DocRegression" $java @("-cp", $cp, "com.ds.harness.DocRegression")
        Invoke-Step "Java/BackupCheck" $java @("-cp", $cp, "com.ds.harness.BackupCheck")
        Invoke-Step "Java/DocExportCheck" $java @("-cp", $cp, "com.ds.harness.DocExportCheck")
        Invoke-Step "Java/DocAskCheck" $java @("-cp", $cp, "com.ds.harness.DocAskCheck")
        Invoke-Step "Java/PdfCheck" $java @("-cp", $cp, "PdfCheck")
        Invoke-Step "Java/OfficeCheck" $java @("-cp", $cp, "OfficeCheck", "build_manual/test_dates.xlsx")
    } else {
        Write-Host "[FAIL] Java 运行阶段：编译未成功，整体跳过"
        $script:fail++
    }

    # ---------- 汇总 ----------
    Write-Host ""
    Write-Host ("==== 总计: PASS=" + $script:pass + " FAIL=" + $script:fail + " ====")
    if ($script:fail -gt 0) {
        $exitCode = 1
    } else {
        $exitCode = 0
    }
} finally {
    Pop-Location
}
exit $exitCode
