param(
    [string]$OutputApk = '',
    [switch]$Unsigned
)

# Build NekoLink with the Android SDK command-line tools (no Gradle).
# Required environment:
#   ANDROID_SDK_ROOT or ANDROID_HOME  - SDK root
# Optional:
#   ANDROID_BUILD_TOOLS               - path to the build-tools directory
#   ANDROID_PLATFORM_JAR              - path to platforms/android-XX/android.jar
#   JAVA_HOME                         - JDK containing javac/keytool
#   PYTHON                            - Python executable
# Release signing (never commit these values):
#   NEKOLINK_KEYSTORE, NEKOLINK_STORE_PASSWORD, NEKOLINK_KEY_PASSWORD, NEKOLINK_KEY_ALIAS
# Without signing variables (or with -Unsigned) an unsigned APK is produced.

$ErrorActionPreference = 'Stop'
$proj = Split-Path -Parent $PSScriptRoot
$android = Join-Path $proj 'android'
$build = Join-Path $android 'build'

$sdk = $env:ANDROID_SDK_ROOT
if ([string]::IsNullOrWhiteSpace($sdk)) { $sdk = $env:ANDROID_HOME }
if ([string]::IsNullOrWhiteSpace($sdk)) { throw 'Set ANDROID_SDK_ROOT (or ANDROID_HOME) to your Android SDK directory.' }
if (-not (Test-Path -LiteralPath $sdk)) { throw "Android SDK not found: $sdk" }

if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_BUILD_TOOLS)) {
    $bt = $env:ANDROID_BUILD_TOOLS
} else {
    $btRoot = Join-Path $sdk 'build-tools'
    $btDir = Get-ChildItem -LiteralPath $btRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName 'aapt2.exe') } |
        Sort-Object { try { [version]$_.Name } catch { [version]'0.0' } } -Descending |
        Select-Object -First 1
    if (-not $btDir) { throw 'No Android build-tools found. Set ANDROID_BUILD_TOOLS to a build-tools directory containing aapt2, d8, zipalign and apksigner.' }
    $bt = $btDir.FullName
}

if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_PLATFORM_JAR)) {
    $platform = $env:ANDROID_PLATFORM_JAR
} else {
    $platformsRoot = Join-Path $sdk 'platforms'
    $platformDir = Get-ChildItem -LiteralPath $platformsRoot -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path (Join-Path $_.FullName 'android.jar') } |
        Sort-Object { try { [int]($_.Name -replace '[^0-9]', '') } catch { 0 } } -Descending |
        Select-Object -First 1
    if (-not $platformDir) { throw 'No Android platform android.jar found. Install platform android-35 or set ANDROID_PLATFORM_JAR.' }
    $platform = Join-Path $platformDir.FullName 'android.jar'
}

function Resolve-JdkTool([string]$name) {
    if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
        $candidate = Join-Path (Join-Path $env:JAVA_HOME 'bin') ($name + '.exe')
        if (Test-Path -LiteralPath $candidate) { return $candidate }
    }
    $cmd = Get-Command ($name + '.exe') -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    throw "Missing JDK tool: $name. Set JAVA_HOME or add it to PATH."
}
$javac = Resolve-JdkTool 'javac'

if (-not [string]::IsNullOrWhiteSpace($env:PYTHON)) {
    $python = $env:PYTHON
} else {
    $py = Get-Command python.exe -ErrorAction SilentlyContinue
    if (-not $py) { throw 'Python 3 is required (set PYTHON or add python.exe to PATH).' }
    $python = $py.Source
}

$appConfig = Get-Content -Raw -Encoding UTF8 -LiteralPath (Join-Path $android 'src\com\neko\link\AppConfig.java')
if ($appConfig -notmatch 'VERSION\s*=\s*"([^"]+)"') { throw 'Could not read VERSION from AppConfig.java.' }
$version = $Matches[1]

$sign = -not $Unsigned -and -not [string]::IsNullOrWhiteSpace($env:NEKOLINK_KEYSTORE) -and -not [string]::IsNullOrWhiteSpace($env:NEKOLINK_STORE_PASSWORD)
if (-not $sign) {
    if ([string]::IsNullOrWhiteSpace($OutputApk)) { $OutputApk = Join-Path $proj 'dist\NekoLink-unsigned.apk' }
} elseif ([string]::IsNullOrWhiteSpace($OutputApk)) {
    $OutputApk = Join-Path $proj "dist\NekoLink-$version.apk"
}
if (-not [IO.Path]::IsPathRooted($OutputApk)) { $OutputApk = Join-Path $proj $OutputApk }
$outDir = Split-Path -Parent $OutputApk
if ($outDir) { New-Item -ItemType Directory -Force -Path $outDir | Out-Null }

if (Test-Path -LiteralPath $build) { Remove-Item -LiteralPath $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build, (Join-Path $build 'gen'), (Join-Path $build 'classes'), (Join-Path $build 'dex') | Out-Null

$toolPath = "$bt;$env:Path"
if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) { $toolPath = (Join-Path $env:JAVA_HOME 'bin') + ';' + $toolPath }
$env:Path = $toolPath

Write-Host '[1/7] aapt2 compile'
& (Join-Path $bt 'aapt2.exe') compile --dir (Join-Path $android 'res') -o (Join-Path $build 'res.zip')
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

Write-Host '[2/7] aapt2 link'
& (Join-Path $bt 'aapt2.exe') link -I $platform -o (Join-Path $build 'base.apk') --manifest (Join-Path $android 'AndroidManifest.xml') -R (Join-Path $build 'res.zip') --java (Join-Path $build 'gen') --auto-add-overlay --min-sdk-version 26 --target-sdk-version 34
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host '[3/7] javac'
$sources = @()
$sources += Get-ChildItem -LiteralPath (Join-Path $android 'src') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
$sources += Get-ChildItem -LiteralPath (Join-Path $build 'gen') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
$argfile = Join-Path $build 'sources.txt'
$sources | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' } | Set-Content -LiteralPath $argfile -Encoding Ascii
$lambdaStubs = Join-Path $bt 'core-lambda-stubs.jar'
$classpath = "$platform;$lambdaStubs"
& $javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath "$platform" -classpath "$classpath" -d (Join-Path $build 'classes') "@$argfile"
if ($LASTEXITCODE -ne 0) { throw 'javac failed' }

Write-Host '[4/7] d8'
$classes = Get-ChildItem -LiteralPath (Join-Path $build 'classes') -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }
& (Join-Path $bt 'd8.bat') --min-api 26 --lib "$platform" --output (Join-Path $build 'dex') @classes
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host '[5/7] package dex'
& $python (Join-Path $PSScriptRoot 'add_dex.py') (Join-Path $build 'base.apk') (Join-Path $build 'dex\classes.dex') (Join-Path $build 'unsigned.apk')
if ($LASTEXITCODE -ne 0) { throw 'add_dex failed' }

Write-Host '[6/7] zipalign'
& (Join-Path $bt 'zipalign.exe') -f -p 4 (Join-Path $build 'unsigned.apk') (Join-Path $build 'aligned.apk')
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

if ($sign) {
    Write-Host '[7/7] apksigner (release signing from environment)'
    if (-not (Test-Path -LiteralPath $env:NEKOLINK_KEYSTORE)) { throw "Keystore not found: $($env:NEKOLINK_KEYSTORE)" }
    if ([string]::IsNullOrWhiteSpace($env:NEKOLINK_KEY_PASSWORD)) { $env:NEKOLINK_KEY_PASSWORD = $env:NEKOLINK_STORE_PASSWORD }
    $alias = $env:NEKOLINK_KEY_ALIAS
    if ([string]::IsNullOrWhiteSpace($alias)) { $alias = 'nekolink' }
    & (Join-Path $bt 'apksigner.bat') sign --ks $env:NEKOLINK_KEYSTORE --ks-key-alias $alias --ks-pass env:NEKOLINK_STORE_PASSWORD --key-pass env:NEKOLINK_KEY_PASSWORD --out $OutputApk (Join-Path $build 'aligned.apk')
    if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }
    & (Join-Path $bt 'apksigner.bat') verify --verbose $OutputApk
    if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }
} else {
    Write-Host '[7/7] unsigned build (set NEKOLINK_KEYSTORE and passwords to sign)'
    Copy-Item -LiteralPath (Join-Path $build 'aligned.apk') -Destination $OutputApk -Force
}
Get-Item -LiteralPath $OutputApk | Select-Object FullName, Length
