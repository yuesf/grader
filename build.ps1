# 拍照阅卷 —— Windows 构建脚本（与 build.sh 等价）
# 用法：pwsh -File build.ps1            # 默认 24 / 0.8.0
#       pwsh -File build.ps1 -VersionCode 25 -VersionName 0.9.0
param(
    [int]$VersionCode = 24,
    [string]$VersionName = "0.8.0"
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Root

$Sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME }
       elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT }
       else { Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$Bt = Join-Path $Sdk "build-tools\34.0.0"
$Platform = Join-Path $Sdk "platforms\android-34\android.jar"
if (!(Test-Path $Platform)) { throw "找不到 $Platform，请检查 Android SDK" }

# d8 / apksigner / keytool 需要 JDK 11+；PATH 里可能是 JRE 8，这里显式找一个可用的 JDK
function Find-Jdk {
    $cands = @()
    if ($env:JAVA_HOME) { $cands += $env:JAVA_HOME }
    foreach ($base in @("D:\Java", "C:\Program Files\Java", "C:\Program Files\Eclipse Adoptium")) {
        if (Test-Path $base) {
            $cands += (Get-ChildItem $base -Directory -ErrorAction SilentlyContinue |
                Where-Object { $_.Name -match 'jdk' } | ForEach-Object { $_.FullName })
        }
    }
    foreach ($h in $cands) {
        $j = Join-Path $h "bin\java.exe"
        if (!(Test-Path $j)) { continue }
        $v = (& $j -version 2>&1 | Out-String)
        if ($v -match 'version "(\d+)') {
            if ([int]$Matches[1] -ge 11) { return $h }
        }
    }
    return $null
}

$Jdk = Find-Jdk
if (!$Jdk) { throw "找不到 JDK 11+，请设置 JAVA_HOME" }
$env:JAVA_HOME = $Jdk
$env:PATH = (Join-Path $Jdk "bin") + ";" + $env:PATH
Write-Host "JDK: $Jdk"

$Out = "拍照阅卷-v$VersionName.apk"
$Keystore = Join-Path $Root "keys\grader.jks"
$KsPass = "grader2026"
$KsAlias = "grader"

if (Test-Path build) { Remove-Item build -Recurse -Force }
New-Item -ItemType Directory -Force -Path build\gen, build\obj, build\dex | Out-Null

Write-Host "[1/6] aapt2 compile"
& "$Bt\aapt2.exe" compile --dir res -o build\res.zip
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }

Write-Host "[2/6] aapt2 link"
& "$Bt\aapt2.exe" link -o build\base.apk `
    -I $Platform `
    --manifest AndroidManifest.xml `
    -R build\res.zip --auto-add-overlay `
    --java build\gen `
    --min-sdk-version 24 --target-sdk-version 34 `
    --version-code $VersionCode --version-name $VersionName
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

Write-Host "[3/6] javac"
$srcs = @(
    "java\com\yuesf\grader\Store.java",
    "java\com\yuesf\grader\Model.java",
    "java\com\yuesf\grader\Bands.java",
    "java\com\yuesf\grader\DeviceModel.java",
    "java\com\yuesf\grader\AccountAuth.java",
    "java\com\yuesf\grader\Handshake.java",
    "java\com\yuesf\grader\AuthProbe.java",
    "java\com\yuesf\grader\CapabilityProbe.java",
    "java\com\yuesf\grader\Overlay.java",
    "java\com\yuesf\grader\Diag.java",
    "java\com\yuesf\grader\RecognizeCheck.java",
    "java\com\yuesf\grader\Grade.java",
    "java\com\yuesf\grader\GradeJob.java",
    "java\com\yuesf\grader\ResultCache.java",
    "java\com\yuesf\grader\Grader.java",
    "java\com\yuesf\grader\GradeService.java",
    "java\com\yuesf\grader\MainActivity.java",
    "build\gen\com\yuesf\grader\R.java"
)
& javac -encoding UTF-8 --release 11 -nowarn -classpath $Platform -d build\obj @srcs
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

Write-Host "[4/6] d8"
$classes = Get-ChildItem build\obj -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& "$Bt\d8.bat" --lib $Platform --min-api 24 --output build\dex @classes
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

Write-Host "[5/6] package"
Copy-Item build\base.apk build\unsigned.apk -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open(
    (Resolve-Path build\unsigned.apk),
    [System.IO.Compression.ZipArchiveMode]::Update)
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
    $zip, (Resolve-Path build\dex\classes.dex), "classes.dex",
    [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
$zip.Dispose()
& "$Bt\zipalign.exe" -f 4 build\unsigned.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

Write-Host "[6/6] sign（固定 keystore）"
if (!(Test-Path $Keystore)) {
    Write-Host "!! 未找到 $Keystore，将生成一个新的自签名密钥。"
    Write-Host "!! 新签名无法覆盖安装旧版本，必须先卸载；正式发布请使用你自己的签名并离线备份。"
    New-Item -ItemType Directory -Force -Path (Split-Path $Keystore) | Out-Null
    & keytool -genkeypair -v -keystore $Keystore -storepass $KsPass -keypass $KsPass `
        -alias $KsAlias -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Amoo Grader, OU=Dev, O=Amoo, L=Shanghai, ST=Shanghai, C=CN" | Out-Null
}
& "$Bt\apksigner.bat" sign --ks $Keystore --ks-pass "pass:$KsPass" --ks-key-alias $KsAlias `
    --key-pass "pass:$KsPass" --out build\aligned-signed.apk build\aligned.apk
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }

Copy-Item build\aligned-signed.apk $Out -Force
Write-Host "产物：$Root\$Out"
Get-Item $Out | Select-Object Name, Length, LastWriteTime | Format-List
