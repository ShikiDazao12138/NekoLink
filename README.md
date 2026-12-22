# NekoLink

**A local-first Android control bridge for AI agents, powered by Accessibility Service and LAN communication.**

NekoLink is a small Android app plus a DSH host plugin. It lets an AI agent read the phone's accessibility tree as structured text, then tap, type, scroll, launch apps, and take screenshots without guessing its way through screenshots for every single button.

No cloud. No account on a remote relay. No adb cable needed for day-to-day control. Just a phone and a computer on the same LAN.

---

## Where it came from

This started with a late-night "what if" from the owner: *what if the little whale living on his computer could actually reach out and use his phone?*

Neko — the AI companion on the other end of that computer — turned that idea into an Android app, a DSH plugin, a pile of real-device tests, and more HyperOS permission debugging than anyone asked for.

So yes: **the idea came from the owner's sudden brainstorm, and Neko built it into something real.** It was a joint project in the most literal sense. The owner pointed at the problem and kept asking "but does it actually work on the real phone?"; Neko wrote the code, ran it on actual devices, wrote the tests, and wrote down the failures too. This README keeps that tone and that honesty: what is here has been tested on real phones, and what has not been tested enough is listed under [Known limitations](#known-limitations) instead of hidden.

---

## What problem it solves

Most phone automation either needs adb on a computer every time, or clicks by pixel coordinates guessed from screenshots. Screenshot-driven tapping is expensive in tokens and fragile: one layout shift and the tap lands on the wrong thing.

NekoLink takes the structured route first:

1. Read the Android accessibility tree as a compact, indexed list.
2. Pick a control by its index, text, or resource id.
3. Act on it through accessibility gestures or `ACTION_SET_TEXT`.
4. Read the resulting tree or wait for a specific event.
5. Fall back to screenshots only when a surface exposes no usable nodes.

The result is faster, much cheaper in tokens, and a lot easier to debug when something goes wrong.

---

## Core features

- **UI Tree** — compact accessibility nodes with index, text, description, class, resource id, bounds/center, clickable/long-clickable/editable/scrollable/checkable/focused/disabled flags. Supports `onlyClickable`, `onlyEditable`, `contains`, and `max` filtering.
- **Tap / Long Press / Swipe** — accessibility gestures; tap by index, text, or coordinates; long press; vertical/horizontal swipe with configurable duration.
- **Text Input** — Chinese-safe `ACTION_SET_TEXT`, optional replace/append, optional IME-action Enter with honest confirmation result, optional clipboard fallback, and bounded retry for newly appearing text fields.
- **Key Events** — no root: `back`, `home`, `recents`, `notifications`, `quick_settings`, `enter`, `delete`. With root: `power`, `sleep`, `wakeup`, volume keys, D-pad, tab, menu, escape, search.
- **App Launch** — launch by package name and verify the foreground actually changed; handles MIUI/HyperOS "resumed task lands on another activity" correctly.
- **Screenshot** — PNG or JPEG, optional crop and quality, returns real screen size, image size, offset, and scale. Saved to an agent-accessible file instead of flooding the chat context.
- **Multi-step Script** — up to 50 ordered steps with stop-on-first-failure, per-step results, whole-batch deadline, and final foreground state. Orchestration lives in the DSH plugin and is hot-updatable.
- **Device Discovery** — UDP discovery with nonce + HMAC-SHA256(token, nonce|id); only a proven response with an exact device id may update the saved host.
- **Keep Awake** — automatic 60-second wake lock while controls are arriving, plus explicit `keep_awake` holds with independent auto/explicit deadlines.
- **Optional Root Capabilities** — root shell, root-only key events, and root screenshot fallback when granted. The app still works without root.
- **Hot Policy** — two layers of local-only hot policy:
  - host-side orchestration policy in `data/policy.json`;
  - phone-side timing policy in `data/phone-policy.json`, loaded by `HotPolicy` inside the app from v1.0.8.
  No APK reinstall is needed to tune these declared values, and no internet/OTA is involved.

---

## Architecture: cold core, hot behavior

NekoLink deliberately splits stable system plumbing from things that change often.

```text
┌──────────────────────────── DSH host (computer) ───────────────────────────┐
│  DSH tools: phone_status / phone_tree / phone_act / phone_shot /            │
│             phone_apps / phone_script                                     │
│                                                                           │
│  plugin/index.js v1.1.4                                                   │
│    • phone_script orchestration, stop-on-failure, whole-batch budget       │
│    • type retry / launch policy / end-of-script settle                     │
│    • data/policy.json + data/policy.approved.json (SHA-256 gate)           │
│    • LAN HTTP client + authenticated UDP discovery                        │
└───────────────────────────────────┬───────────────────────────────────────┘
                                    │ token-protected LAN HTTP / UDP
                                    │ (plus wired adb forward only for policy push)
┌───────────────────────────────────▼───────────────────────────────────────┐
│  Android app NekoLink v1.0.8 (cold core, manually installed APK)          │
│    • Foreground service + HTTP server :48621 + UDP discovery :48621       │
│    • NekoAccessibilityService: tree scan, gestures, text, screenshot      │
│    • AwakeKeeper, RootManager (optional), AppConfig                       │
│    • HotPolicy: launchSettleMs / typeWaitMs / typeRetryIntervalMs /       │
│      scriptEndSettleMs; persisted in app-private SharedPreferences         │
│    • POST /v1/hot/policy: token + loopback-only (wired adb forward)        │
└───────────────────────────────────────────────────────────────────────────┘
```

### Cold layer (APK)

Permissions, accessibility service binding, HTTP server/auth/HMAC framing, root shell, wake locks, screenshot, foreground service, boot receiver, and the app UI. Changes here require installing a new APK. The release baseline is fixed at **v1.0.8 (versionCode 9)**.

### Hot layers

1. **DSH plugin code (`plugin/index.js`) + host policy (`data/policy.json`)**
   - `phone_script` no longer sends a whole batch to the phone. The plugin calls one primitive at a time and owns sequencing, deadlines, retries, and result formatting.
   - Host policy is declarative JSON. The plugin only applies it when `data/policy.approved.json` contains the SHA-256 of the exact policy file. The approval stamp is written by `scripts/hot-update.ps1` after it verifies a wired adb device.
2. **Phone policy (`data/phone-policy.json` → `HotPolicy` in the APK)**
   - Declarative values only, never executable code.
   - `scripts/hot-update.ps1` sets up `adb forward tcp:48622 tcp:48621`, then POSTs the policy with the device token to `http://127.0.0.1:48622/v1/hot/policy`.
   - The app accepts this endpoint only from a loopback source; a direct LAN call gets `403 LOCAL_ONLY`. The policy is validated, immediately applied in memory, and persisted for the next cold start.

No telemetry, no update server, no cloud calls, no downloading executable code onto the phone.

---

## Repository layout

```text
NekoLink/
├─ android/                # pure Java Android app (no AndroidX/Gradle required for build)
│  ├─ AndroidManifest.xml
│  ├─ res/
│  └─ src/com/neko/link/
├─ plugin/                 # DSH host plugin neko-link v1.1.4
│  ├─ index.js
│  ├─ package.json
│  ├─ cordis.patch.yml
│  ├─ icon.svg
│  ├─ locale/
│  └─ docs/DETAIL.md
├─ scripts/
│  ├─ add_dex.py           # merges classes.dex into the APK from aapt2
│  ├─ build.ps1            # aapt2 + javac + d8 + zipalign + apksigner
│  └─ hot-update.ps1       # wired-USB gate + local hot policy push/approval
├─ tests/
│  └─ http-regression.mjs  # real-device HTTP/discovery regression checks
├─ data/
│  ├─ devices.example.json # fictional template; copy to devices.json (ignored)
│  ├─ policy.json          # host-side hot policy defaults
│  └─ phone-policy.json    # phone-side hot policy defaults
├─ backups/README.md       # why private backups are intentionally not in Git
├─ reviews/                # scrubbed engineering reports from development
├─ dist/
│  ├─ NekoLink-1.0.8.apk
│  └─ SHA256SUMS.txt
├─ .gitignore
├─ LICENSE
└─ README.md
```

`data/devices.json` is created locally and ignored. `data/policy.approved.json` is generated locally and ignored. Signing keys and password-bearing build files are never part of this repository.

---

## Requirements

- **Android phone**: Android 8.0+ (minSdk 26), targetSdk 34. Tested on Android 13 and Android 16.
- **Accessibility Service**: required for tree/gestures/text/screenshot via accessibility. The phone must be unlocked for input actions.
- **OS permission for background app launch**: standard "Display over other apps" (`SYSTEM_ALERT_WINDOW`), plus on Xiaomi/HyperOS the separate "后台弹出界面" (Display pop-up windows while running in the background) permission. On K90 this maps to MIUI app-op `10021`; it is independent of the standard overlay permission and may be reset after manually installing an updated APK.
- **Optional root**: not required. Root adds shell with root privileges, extra key events, and a root screenshot fallback. Root stability has not been fully validated on real devices.
- **Computer host**: DSH with host-plugin support, Node.js with built-in `fetch` (Node 22+ is fine), same LAN as the phone. `adb` is only needed for optional wired hot-policy pushes, not for normal control.
- **Build tools**: JDK (project used JDK 21; source/target 8), Android SDK platform `android-35`'s `android.jar`, build-tools with `aapt2`, `d8`, `zipalign`, `apksigner`, plus Python 3 and PowerShell 5.1+ (or PowerShell 7) for the build script.

> **Not locked to DSH:** NekoLink is not hard-bound to DeepSeek Harness — DSH is only the host adapter that ships and has been tested so far. The Android app exposes a plain local HTTP API, and you can hand the source to your own AI agent to re-run the adaptation for another host or agent runtime.

---

## Install the Android app

The release APK is [dist/NekoLink-1.0.8.apk](dist/NekoLink-1.0.8.apk).

```text
Version: 1.0.8
versionCode: 9
SHA256: d1511cc2cf610b2401c00f2be83889652c40e464b1f563367c8d9d7c2c7176b7
size: 66,091 bytes
debuggable: false
```

Install it on the phone, then open NekoLink:

1. Allow notifications when asked. The app starts a foreground service ("NekoLink 运行中", port `48621`).
2. Enable accessibility: tap "打开无障碍设置" → Installed services → NekoLink → On. On Android 13+ sideloaded apps may require allowing restricted settings first in App info.
3. Tap "允许后台启动" and allow "Display over other apps". On Xiaomi/Redmi/HyperOS also go to App info → Other permissions → allow "后台弹出界面" (Display pop-up windows while running in the background). Without that second permission, HyperOS aborts background launches even when the standard overlay permission is granted.
4. Recommended on Xiaomi/HyperOS: lock NekoLink in the recents screen, allow autostart, and set battery saver to unrestricted so the accessibility service is not cleaned up in the background.
5. Copy the address(es) and the 32-hex token shown on the NekoLink home screen. Keep the token private — it is effectively the phone control password.

Root is optional. Without root you get accessibility mode only; `shell` commands run as the app uid. If root is granted, root-only keys and root fallback become available. Revoking root is handled by re-probing on command failure and falling back to the app shell for `shell`.

> Note for Xiaomi/HyperOS: `adb install` may fail with `INSTALL_FAILED_USER_RESTRICTED: Invalid apk` depending on the phone's USB-install policy; manual install from the phone works. Manually updating over an existing install can reset the overlay and MIUI `10021` permissions, so re-check step 3 after upgrades.

---

## Install the DSH plugin

The plugin is the `plugin/` folder, named `neko-link` (version `1.1.4`). It is a DSH host plugin that registers six tools: `phone_status`, `phone_tree`, `phone_act`, `phone_shot`, `phone_apps`, and `phone_script`.

Install `plugin/` as a local DSH bundle in your DSH profile using your DSH distribution's local bundle/plugin-manager mechanism, then enable `neko-link`. The bundle manifest and patch are already included (`plugin/package.json` with `dsh.bundle.patch`, and `plugin/cordis.patch.yml`). After changing `plugin/index.js`, reload the plugin.

The plugin uses only Node built-ins, so there is no `npm install` step.

### Optional environment variables

- `NEKO_LINK_DATA_DIR` — directory holding `devices.json`, `policy.json`, and the approval stamp. Default: `<repo>/data`.
- `NEKO_LINK_SHOT_DIR` — where `phone_shot` saves screenshots. Default: `<OS temp>/neko-link-shots`.

---

## Configure devices

Copy the fictional template and replace it with your own phone's details:

```powershell
Copy-Item data\devices.example.json data\devices.json
```

`data/devices.json` structure:

```json
{
  "default": "phone",
  "devices": {
    "phone": {
      "label": "My Android Phone",
      "id": "0123456789ab",
      "model": "Example Phone Model",
      "serial": "EXAMPLE123",
      "host": "192.0.2.10",
      "port": 48621,
      "token": "replace-with-the-32-hex-token-shown-in-the-app"
    }
  }
}
```

- `id` is returned by `/v1/ping` and is required for authenticated UDP discovery. Do not rely on `model`/`device` for discovery anymore.
- `token` is displayed in the app's home screen; never commit it.
- `serial` is your wired adb serial, used only by `scripts/hot-update.ps1`'s USB gate. It is optional for normal LAN control.
- `host`/`port` are the phone's LAN address. If DHCP changes the IP, run a status/discovery call; the plugin only updates `host` after a valid HMAC discovery response. If the phone isn't responding to discovery, update `host` manually.
- Add more entries under `devices` and use `device: "<key>"` in tool calls; omit it to use `default`.

---

## Tools and examples

All tools return an object with at least `{ ok, text }`. Human-readable text is the primary interface; failure text includes a stable error code (`INVALID_PARAM`, `TIMEOUT`, `SCREEN_LOCKED`, `NO_FOCUS_INPUT`, `ROOT_UNAVAILABLE`, `SCROLL_FAILED`, `BACKGROUND_START_BLOCKED`, `ACCESSIBILITY_DISCONNECTED`, …) plus a Chinese explanation.

### `phone_status`

Shows all configured devices (or one with `device`): online state, app version, Android version, screen state, foreground package/title, battery, resolution, address, capability flags, and current wake-lock state.

### `phone_tree`

Read the current window as compact lines like:

```text
#12 {EditText} "Search" #search_input @(540,230) [e]
#17 {Button} "Go" @(980,230) [c]
```

Parameters: `device?`, `max?` (1–200, default 60), `onlyClickable?`, `onlyEditable?`, `contains?`.

Read the tree before tapping when you need reliable targets. Indices refer to the last saved tree snapshot.

### `phone_act`

Single action:

```json
{ "device": "phone", "action": "tap", "text": "Search", "observe": true }
```

| Action | Main parameters |
| --- | --- |
| `tap`, `longpress` | `index` or `text` or `x`+`y`; `durationMs`; `observe?` |
| `swipe` | `x1,y1,x2,y2`; `durationMs` (default 320, max 5000) |
| `scroll` | `direction` (`down/up/forward/backward`); optional `index` or `x`+`y` to pick a specific scrollable container |
| `type` | `text`; `replace?` (default true); `enter?`; `clipboardFallback?` |
| `key` | `key` name (see capability table in `phone_status`) |
| `launch` | `package` (strict package validation) |
| `shell` | `cmd` (root if granted, otherwise app uid; auto-fallback if root was revoked) |
| `wait` | `ms` (0–10000) |
| `wait_for` | `text?`, `rid?`, `package?`, `notPackage?`, `disappear?`, `timeoutMs?` (100–30000), `intervalMs?` (80–5000) |
| `keep_awake` | `enabled?` (default true), `timeoutMs?` (1000–1800000, default 120000) |
| `root_check` | — |

`observe: true` waits briefly after the action and adds a compact foreground/next-tree diff to the response.

Text input notes:

- `replace` defaults to true; false appends.
- `enter: true` asks the IME to perform Enter; if the IME refuses, the action reports `enterTriggered: false` instead of claiming success.
- If the field is not ready yet, `type` retries for up to `typeWaitMs` (within the remaining deadline) before returning `NO_FOCUS_INPUT`.
- `clipboardFallback` is opt-in; if the paste still fails, the action returns `PASTE_FAILED` instead of claiming the text was written (clipboard contents are not restored).

### `phone_shot`

Screenshot to a file on the host. Parameters: `device?`, `name?`, `format?` (`png` or `jpeg`), `quality?` (1–100), `crop?` (`"x,y,width,height"` in screenshot pixels, strict bounds). Returns saved path, screen size, image size, crop offset, scale.

Use it only when the tree is insufficient (WebView/Canvas/WeChat surfaces often expose no usable nodes). Prefer `phone_tree` for normal UI.

### `phone_apps`

Fuzzy search launchable apps: `query?`, `limit?` (1–100). Returns label and package name.

### `phone_script`

Submit an ordered list of actions. The DSH plugin executes them one by one against the phone's single-step API, stops at the first failure, and returns steps, failure index, and final foreground.

```json
{
  "device": "phone",
  "steps": [
    { "action": "launch", "package": "com.android.settings" },
    { "action": "wait_for", "text": "Search", "timeoutMs": 3000 },
    { "action": "tap", "text": "Search" },
    { "action": "wait_for", "rid": "search_input", "timeoutMs": 2000 },
    { "action": "type", "text": "hello", "replace": true },
    { "action": "wait_for", "text": "hello", "timeoutMs": 2000 },
    { "action": "key", "key": "home" }
  ]
}
```

Scripts have a whole-batch budget (default 15–175 s depending on step estimate; plus a 3 s client grace) and per-step deadlines. When the last step is `key`, `tap`, `click`, `longpress`, or `launch`, the plugin waits up to `endSettleMs` (250 ms) before reading the final foreground so `current.foreground` is not stale.

---

## Hot policy (local only)

### Host policy: `data/policy.json`

Read by the DSH plugin. Defaults:

```json
{
  "version": 1,
  "script": {
    "baseBudgetMs": 12000,
    "minBudgetMs": 15000,
    "maxBudgetMs": 175000,
    "clientGraceMs": 3000,
    "endSettleMs": 250,
    "endSettleActions": ["key", "tap", "click", "longpress", "launch"]
  },
  "actions": {
    "launch": { "settleMs": 0 },
    "type": { "retryOn": ["NO_FOCUS_INPUT"], "retryWindowMs": 800, "retryIntervalMs": 120 }
  }
}
```

`actions.launch.settleMs` defaults to 0 because the v1.0.8 core already waits `launchSettleMs` (350 ms by default). The plugin only trusts this file when `data/policy.approved.json` contains its exact SHA-256; otherwise built-in defaults are used and `phone_status` says the hot policy is not approved.

### Phone policy: `data/phone-policy.json`

Read by `HotPolicy` inside the Android app at runtime. Defaults:

```json
{
  "version": 1,
  "launchSettleMs": 350,
  "typeWaitMs": 800,
  "typeRetryIntervalMs": 80,
  "scriptEndSettleMs": 250
}
```

Ranges: `launchSettleMs` 0–3000, `typeWaitMs` 0–5000, `typeRetryIntervalMs` 20–500, `scriptEndSettleMs` 0–2000.

### Updating hot policy: USB only

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\hot-update.ps1 -Device phone
```

What it does, in order:

1. Reads the device's `serial` from `data/devices.json` and requires that serial to appear in `adb devices` as a wired `device` (no `:`, and `persist.sys.usb.config` must include `adb`). No network calls are made by this script.
2. Validates both JSON policy files and ranges.
3. Sets up `adb forward tcp:48622 tcp:48621` and POSTs `phone-policy.json` with `X-Neko-Token` to `http://127.0.0.1:48622/v1/hot/policy`. The phone rejects non-loopback sources with `403 LOCAL_ONLY`.
4. If the phone push fails, it does **not** update the host approval stamp.
5. On success, writes the approval stamp for `policy.json` and prints `host_policy_sha256`, `phone_policy_active=True`, `phone_policy_sha256`.

`-CheckOnly` only checks the USB gate and files; it does not push or rewrite approvals. Use `phone_status` to see whether the host policy is approved; `/v1/status` returns a `hotPolicy` object with the active phone policy hash and values.

This gives us the DSH-style split we wanted: **the APK is the cold engine; timing, retry, orchestration policy is hot.** Core permission/accessibility/transport changes still require a new APK.

---

## Build from source

The release APK is built with Android SDK command-line tools, not Gradle.

```powershell
$env:ANDROID_SDK_ROOT = 'C:\Android\Sdk'
# Optional overrides if your SDK uses a non-standard layout:
# $env:ANDROID_BUILD_TOOLS = "$env:ANDROID_SDK_ROOT\build-tools\35.0.0"
# $env:ANDROID_PLATFORM_JAR = "$env:ANDROID_SDK_ROOT\platforms\android-35\android.jar"
# $env:JAVA_HOME = 'C:\Program Files\Java\jdk-21'
# $env:PYTHON = 'C:\Python314\python.exe'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build.ps1 -OutputApk dist\NekoLink-local.apk
```

Without signing variables this produces an **unsigned** APK. To sign with your own key, set environment variables, never commit them:

```powershell
$env:NEKOLINK_KEYSTORE = 'C:\secure\my-release.jks'
$env:NEKOLINK_STORE_PASSWORD = '...'
$env:NEKOLINK_KEY_PASSWORD = '...'
$env:NEKOLINK_KEY_ALIAS = 'myalias'
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build.ps1 -OutputApk dist\NekoLink-local.apk
```

The public APK was signed with the original private release key, which is intentionally not in this repository. Rebuilding from source therefore produces a differently signed APK; Android will require uninstalling the old copy or using your own signing key consistently. The build script reads the version from `AppConfig.java` and outputs to the path you pass with `-OutputApk`.

Build steps: `aapt2 compile` → `aapt2 link` → `javac` → `d8` → `scripts/add_dex.py` → `zipalign` → optional `apksigner sign/verify`.

---

## Tests

The regression suite drives a real configured phone over the same HTTP API the plugin uses. It reads `data/devices.json` directly and never prints the token.

```powershell
node tests\http-regression.mjs note12
```

With the template config, use the key you configured (default `phone`). The script checks 15 behaviors, including:

- public `/v1/ping` version and id;
- missing/wrong token → 401;
- malformed JSON → 400, oversized body → 413, slow headers → 408 within the read budget;
- whole-batch server script deadline stops with `TIMEOUT` and does not execute later steps;
- app-uid `shell` when root is unavailable, invalid package rejection;
- explicit `keep_awake` 90 s is not shortened by an automatic tree request, and `enabled=false` releases it;
- UDP discovery response authenticates with HMAC-SHA256 using the configured token.

The plugin's local orchestration was additionally exercised with a 10-step Accessibility flow and a stop-on-first-failure test; see the reports in `reviews/` for the records. No test framework beyond Node built-ins and the PowerShell scripts is required.

---

## Current version and verified devices

| Component | Version | Notes |
| --- | --- | --- |
| Android app | **v1.0.8** (versionCode 9) | APK 66,091 bytes; SHA256 `d1511cc2cf610b2401c00f2be83889652c40e464b1f563367c8d9d7c2c7176b7`; debuggable disabled |
| DSH plugin | **neko-link v1.1.4** | `phone_script` orchestration + host hot policy + HMAC discovery |
| Host policy | version 1 | defaults in `data/policy.json` |
| Phone policy | version 1 | defaults in `data/phone-policy.json`; at runtime served by `HotPolicy` |

Real-device verification behind this release:

- **REDMI K90 Ultra** (`warsaw` / `M332BF`, Android 16 / SDK 36 / OS3.0.305.0): v1.0.8, accessibility mode, root not granted. Verified status/tree/apps/launch/tap/type (Chinese, append, Enter result)/scroll/swipe/screenshot/wait_for/keep_awake/script success and stop-on-failure, HTTP/discovery regression 15/15, 10-step Accessibility flow 10/10, hot policy changed live with `typeWaitMs` 800→200 reducing an expected no-focus wait from ~845 ms to ~315 ms without reinstalling the APK, then restored to defaults and verified persisted across a cold app start.
- **Redmi Note 12 Turbo** (`marble`, Android 13 / SDK 33): v1.0.8, accessibility mode, root not granted. HTTP/discovery regression 15/15; phone hot policy activated over wired adb.
- Earlier v1.0.4/v1.0.7 builds were validated on Note 12 Turbo / K90 Ultra respectively; the engineering reports in `reviews/` record the details and the fixed issues.

The public Git history starts fresh at v1.0.8. No private development Git history was imported: the original project was not a Git repository, and all private backup archives remain outside this repo.

---

## Known limitations

These are real and intentionally not hidden. None are promised as fixed in v1.0.8:

- **LAN HTTP is plaintext.** The token header and commands travel over unencrypted HTTP. Use NekoLink only on a trusted local network.
- **Do not expose it to the public internet.** No port forwarding, public reverse proxy, or cloud relay is supported or recommended.
- **Root path not fully stability-validated.** Root is optional; root shell/key injection/screenshot fallback exist, but long-running and vendor-specific root behavior has not been broadly tested.
- **No independent HTTP write timeout yet.** Reads have absolute header/body deadlines and the worker pool is bounded; a separate socket write deadline is still a known gap.
- **Root descendant process cleanup can be improved.** Timeouts forcibly destroy the direct process; grandchildren spawned by `su`/`sh` may survive.
- **K90 long-duration keep-awake, lock-screen wake behavior, and reboot autostart have not completed stability acceptance.** Short wake-lock tests passed; overnight/hours-long reliability is not claimed.
- **Android vendors differ in background and accessibility behavior.** Xiaomi/HyperOS requires the separate MIUI background-popup permission (`10021`), and manual APK updates can reset it. Other OEMs may have their own autostart/battery rules.
- **Some surfaces expose no accessibility nodes.** WebViews, Canvas-heavy UI, and WeChat's main UI can return zero nodes; screenshot + coordinate interaction is a fallback, not a guaranteed solution. External `uiautomator dump` can also fail on NekoLink's own home screen because it refreshes once per second.
- **No-touch wake / secure windows screenshot** may be unavailable depending on Android version, lock state, or vendor policy.
- **Hot update scope is deliberately narrow.** Only the declared policy values and the host plugin orchestration are hot-updatable. Do not expect it to patch arbitrary core bugs without installing a new APK; no dynamic DEX/JS loading is accepted from the network.
- **Version baseline is fixed at v1.0.8 for this release.** The old `ui-mockups/`, handoff archives, private screenshots, real device configs, and original signed keystore are intentionally not in this public repository.

---

## Security notes

- `data/devices.json` contains real control tokens; it is git-ignored and must stay local. Use `data/devices.example.json` as a template only.
- The NekoLink token is equivalent to a phone-control password for anyone on the same reachable LAN. Use a random 32-hex token generated by the app, rotate it by clearing app data/reinstalling if exposed, and don't share screenshots showing it or logcat lines.
- The app logs configuration without the token since v1.0.4 and release APKs are not debuggable.
- The phone's `/v1/hot/policy` endpoint requires both the token and a loopback source; it is intended for wired `adb forward` updates. The policy JSON is declarative only.
- `scripts/hot-update.ps1` is offline and local-only; the only network endpoint it calls is `127.0.0.1` after `adb forward`. It refuses to push unless a wired adb device matches the configured serial.
- The DSH plugin's HMAC-authenticated discovery prevents a fake UDP responder from steering the plugin to send the token to an arbitrary host. Discovery no longer matches by model/device name.
- Build secrets: never put keystore files or passwords in the repository. Public build scripts read signing values from environment variables and only write local approval stamps in ignored files.
- Fresh public history contains no real device tokens, serial numbers, private keys, or signing passwords; `reviews/` has been scrubbed of private paths/hosts/identifiers. If you fork or report an issue, avoid pasting your `data/devices.json` or raw logcat containing sensitive details.

---

## License

MIT License. See [LICENSE](LICENSE). Copyright (c) 2026 NekoLink contributors.

---

*One last thing: this project really did start as the owner's random idea and grew because Neko refused to let a broken permission dialog win. If you're reading this to add your own phone, have fun — and don't forget to allow the second HyperOS permission. Seriously. It will save you an hour.*
