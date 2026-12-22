param(
    [string]$Device = 'phone',
    [switch]$CheckOnly
)
# Local-only hot update for NekoLink. No internet access is used.
# 1) Verify the selected phone is connected over wired adb.
# 2) Push the declarative phone hot policy over an adb port-forward loopback
#    endpoint (token-authenticated; the phone rejects non-loopback updates).
# 3) Stamp the host policy file's SHA-256 so the DSH plugin will accept it.
# Both updates are refused unless the wired-device gate passes.
$ErrorActionPreference = 'Stop'
$proj = Split-Path -Parent $PSScriptRoot
$dataDir = Join-Path $proj 'data'
$configPath = Join-Path $dataDir 'devices.json'
$policyPath = Join-Path $dataDir 'policy.json'
$stampPath = Join-Path $dataDir 'policy.approved.json'
$phonePolicyPath = Join-Path $dataDir 'phone-policy.json'
$localPort = 48622

$tempRoot = Join-Path ([IO.Path]::GetTempPath()) 'neko-link-adb-tmp'
$env:TEMP = $tempRoot
$env:TMP = $env:TEMP
New-Item -ItemType Directory -Force -Path $env:TEMP | Out-Null

$adbCmd = Get-Command adb -ErrorAction SilentlyContinue
if (-not $adbCmd) { throw 'adb not found on PATH' }
$adb = $adbCmd.Source

$cfg = Get-Content -Raw -Encoding UTF8 -LiteralPath $configPath | ConvertFrom-Json
$dev = $cfg.devices.$Device
if (-not $dev) { throw "Unknown device key: $Device" }
$serial = [string]$dev.serial
if ([string]::IsNullOrWhiteSpace($serial)) { throw "Device $Device has no serial in devices.json; add its wired adb serial first" }
if ($serial.Contains(':')) { throw "Device $Device serial looks like wireless adb ($serial); wired USB serial required" }

$deviceLines = & $adb devices 2>&1 | Out-String
$escaped = [regex]::Escape($serial)
if ($deviceLines -notmatch "(?m)^$escaped\s+device\s*$") {
    throw "Wired adb device $serial is not connected in state 'device'. Hot update refused."
}
$usbConfig = (& $adb -s $serial shell getprop persist.sys.usb.config 2>&1 | Out-String).Trim()
if ($usbConfig -notmatch '(^|,)adb(,|$)') {
    throw "Device $serial does not report USB adb function (persist.sys.usb.config=$usbConfig). Hot update refused."
}
if (-not (Test-Path -LiteralPath $policyPath)) { throw "Policy file missing: $policyPath" }
if (-not (Test-Path -LiteralPath $phonePolicyPath)) { throw "Phone policy file missing: $phonePolicyPath" }

$policyText = [IO.File]::ReadAllText($policyPath, [Text.Encoding]::UTF8)
try { $policy = $policyText | ConvertFrom-Json } catch { throw 'policy.json is not valid JSON' }
if ([int]$policy.version -ne 1) { throw 'policy.json version must be 1' }

$phonePolicyText = [IO.File]::ReadAllText($phonePolicyPath, [Text.Encoding]::UTF8)
try { $phonePolicy = $phonePolicyText | ConvertFrom-Json } catch { throw 'phone-policy.json is not valid JSON' }
if ([int]$phonePolicy.version -ne 1) { throw 'phone-policy.json version must be 1' }
$ranges = @{
    launchSettleMs = @(0, 3000)
    typeWaitMs = @(0, 5000)
    typeRetryIntervalMs = @(20, 500)
    scriptEndSettleMs = @(0, 2000)
}
foreach ($k in $ranges.Keys) {
    $n = [int]$phonePolicy.$k
    if ($n -lt $ranges[$k][0] -or $n -gt $ranges[$k][1]) {
        throw "phone-policy.json $k out of range $($ranges[$k][0])..$($ranges[$k][1])"
    }
}

$sha = [Security.Cryptography.SHA256]::Create()
try { $hashBytes = $sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($policyText)) } finally { $sha.Dispose() }
$hex = -join ($hashBytes | ForEach-Object { $_.ToString('x2') })

if ($CheckOnly) {
    "USB gate OK (check only): device=$Device serial=$serial host_policy_sha256=$hex phone_policy_present=True"
    exit 0
}

$phoneSha = ''
$forwarded = $false
try {
    & $adb -s $serial forward "tcp:$localPort" "tcp:48621" 2>&1 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'adb forward to phone failed' }
    $forwarded = $true
    $headers = @{ 'X-Neko-Token' = [string]$dev.token }
    $body = [Text.Encoding]::UTF8.GetBytes($phonePolicyText)
    $resp = Invoke-RestMethod -Uri "http://127.0.0.1:$localPort/v1/hot/policy" -Method Post -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body -TimeoutSec 8
    if (-not $resp.ok -or -not $resp.policy -or -not $resp.policy.active) {
        throw 'Phone did not activate hot policy (is NekoLink v1.0.8+ installed?)'
    }
    $phoneSha = [string]$resp.policy.sha256
} catch {
    throw "Phone hot-policy push failed; phone APK must be v1.0.8+ with wired adb. Host stamp NOT updated. $($_.Exception.Message)"
} finally {
    if ($forwarded) { & $adb -s $serial forward --remove "tcp:$localPort" 2>$null | Out-Null }
}

$stamp = [ordered]@{
    version = 1
    policySha256 = $hex
    device = $Device
    serial = $serial
    approvedAt = (Get-Date).ToString('o')
}
$stampDir = Split-Path -Parent $stampPath
New-Item -ItemType Directory -Force -Path $stampDir | Out-Null
[IO.File]::WriteAllText($stampPath, (($stamp | ConvertTo-Json -Depth 5) + "`n"), [Text.UTF8Encoding]::new($false))
"USB gate OK: device=$Device serial=$serial host_policy_sha256=$hex phone_policy_active=True phone_policy_sha256=$phoneSha stamp_written=True"
