# NekoLink 手机端热策略 v1.0.8（2026-12-22）

## 目标

主人指出之前的热更新只在电脑 DSH 插件里；现在要让**手机端本身**也能热更新非核心逻辑：核心 APK 仍走手动安装，但手机侧等待/重试等策略改完只通过 USB 本地推送，不重装 APK、不联网、不做 OTA。

## 实现

### 冷层增量（需最后一次手动装 APK）

- App 版本 v1.0.8，versionCode 9。APK 路径 `<repo>\dist\NekoLink-1.0.8.apk`，66,091 字节，SHA256 `d1511cc2cf610b2401c00f2be83889652c40e464b1f563367c8d9d7c2c7176b7`，debuggable 关闭。
- 新增 `android/src/com/neko/link/HotPolicy.java`：
  - 声明式手机策略字段：`version`(必须1)、`launchSettleMs`(350，0~3000)、`typeWaitMs`(800，0~5000)、`typeRetryIntervalMs`(80，20~500)、`scriptEndSettleMs`(250，0~2000)；超范围/版本不对拒绝。
  - `apply(Context, JSONObject)`：校验→归一化→写 SharedPreferences(`hot_policy_json`、`hot_policy_sha256`)→更新 volatile 内存值，立即生效；返回 active/sha256/字段。
  - `load(Context)`：App 进程启动时读取持久化策略，缺失/非法回退默认。
  - `status()`：给 `/v1/status` 提供 active/sha256/当前字段。
- `LinkHttpServer`：
  - 新增 `POST /v1/hot/policy`：要求 `X-Neko-Token`（沿用统一鉴权），并且只接受 `Socket.getInetAddress().isLoopbackAddress()` 的回环请求；局域网直接请求返回 403 `LOCAL_ONLY`。只有通过 `adb forward` 到手机本机的请求能更新。
  - 合法性错误返回 400 INVALID_PARAM；成功返回 `{ok:true, policy:{...active:true,sha256}}`。
  - `/v1/status` 新增 `hotPolicy` 对象。
  - 三处核心等待改为读取 HotPolicy：launch 成功后的稳定等待＝`min(launchSettleMs, 剩余预算)`；`type` 无焦点输入框等待＝`min(typeWaitMs, 剩余预算)`；服务端 script 末步 settle＝`min(scriptEndSettleMs, 剩余预算)`。
- `NekoAccessibilityService.inputText` 的重试间隔改为 `HotPolicy.typeRetryIntervalMs`（20~500ms）。
- `LinkService.onCreate`、`MainActivity.onCreate` 先调用 `HotPolicy.load(this)` 确保进程冷启动加载已持久化策略。

### 热层更新工具（电脑侧，无 APK 变化）

- 新增 `data/phone-policy.json`（默认值）：`launchSettleMs=350, typeWaitMs=800, typeRetryIntervalMs=80, scriptEndSettleMs=250`，version=1。
- 更新 `scripts/hot-update.ps1`：
  1. 仍只允许有线 adb 设备（serial 无冒号、adb state=device、`persist.sys.usb.config` 含 adb）；不联网。
  2. 校验 `policy.json` 与 `phone-policy.json` JSON/范围。
  3. 运行 `adb -s serial forward tcp:48622 tcp:48621`，带设备 token 把 `phone-policy.json` POST 到 `http://127.0.0.1:48622/v1/hot/policy`；确认手机返回 `ok=true, policy.active=true`，取回 `policy.sha256`；finally 移除端口转发。
  4. 手机策略推送失败时抛错且**不更新**电脑侧 `policy.approved.json`（避免电脑批准但手机未更新）。
  5. 推送成功后写电脑策略批准戳并输出 host_policy_sha256 / phone_policy_active / phone_policy_sha256。
- 手机 APK v1.0.8 保持 66,091 字节；插件仍为 v1.1.4（无需改插件代码）。

## 实测（K90 Ultra，USB 连接，Android 16）

1. 手动安装 v1.0.8，确认 `versionName=1.0.8 versionCode=9`；启动 App；恢复通知/无障碍/悬浮窗/10021 权限后 `phone_status` 在线、无障碍可用、后台启动✓、Root未授权。
2. 首次 `hot-update.ps1 -Device k90`：`USB gate OK ... host_policy_sha256=e45c60e48f1fb84bd7859f38d116ccef37ce8aaf305da35e75d02fa1c3ba4ef7 phone_policy_active=True phone_policy_sha256=0c5363e3caac5400c43937af584adf8031a1645718c8722668a294819674d330 stamp_written=True`。
3. `/v1/status` 的 `hotPolicy`：`{"version":1,"launchSettleMs":350,"typeWaitMs":800,"typeRetryIntervalMs":80,"scriptEndSettleMs":250,"active":true,"sha256":"0c53...d330"}`。
4. 安全反例：用有效 token 从电脑 LAN 地址 `192.0.2.10:48621` POST `/v1/hot/policy` → HTTP 403 `{"ok":false,"error":"LOCAL_ONLY","message":"热策略仅允许通过数据线 ADB 转发到本机回环地址更新"}`，手机策略未变。
5. 基线行为：NekoLink 首页（无 EditText）发 `POST /v1/act {"action":"type","text":"hot-policy-probe"}` → `NO_FOCUS_INPUT`，耗时 **845ms**（对应 typeWaitMs=800）。
6. **手机端热更新实测**：只把电脑 `data/phone-policy.json` 的 `typeWaitMs` 800→200（不改 APK、不重装、不重启 App），运行 `hot-update.ps1 -Device k90` → `phone_policy_active=True phone_policy_sha256=c25cdfbc522b5ae152e0e2814c3d117f99e9ea7752a5047d714a689dee8f1d91`；随后 `/v1/status` 立即显示 `typeWaitMs=200` 和新哈希；同样无焦点 type 探针耗时降到 **315ms**。证明手机端核心确实读取并热应用了新策略。
7. 恢复默认 `typeWaitMs=800`：从备份 `backups/phone-policy-default.json` 恢复文件并再次 `hot-update.ps1 -Device k90` → `phone_policy_sha256=0c5363e3...d330`，status `typeWaitMs=800 active=true`。
8. 持久化验证：`adb shell am force-stop com.neko.link` 后重新冷启动，`/v1/status` 仍显示 `hotPolicy.active=true, typeWaitMs=800, sha256=0c53...`，说明策略已落盘；force-stop 后 HyperOS 需要重新启用无障碍，已重新设置并确认 `a11yConnected=True`，手机最后停在系统桌面。
9. 直接 HTTP/发现回归 `tests/http-regression.mjs k90`（已更新期望 1.0.8）：**15/15 PASS**（ping 1.0.8、401、坏 JSON 400、超大 body 413、慢头约5.28s 408、script deadline 748ms 停、app-uid shell、非法包名、keep_awake 90s、UDP HMAC 等）。
10. K90 当前状态：v1.0.8、无障碍可用、Root未授权、通知/无障碍/悬浮窗/10021 均允许、phonePolicy 默认800已激活、桌面前台；电脑 host policy 批准戳仍然有效、插件 v1.1.4 显示热策略已批准。

## 边界与安全说明

- **仍需要冷层的情况**：修改 HotPolicy 的字段集合/解释逻辑、新增动作/权限/传输/服务代码，必须出新 APK 手动安装。手机端热更新的是声明式参数，不是任意 Java/DEX/JS。
- 手机端 `/v1/hot/policy` 要求令牌 + 回环来源；正常 LAN 接口看不到/改不了手机热策略。电脑端 hot-update 脚本自身也只在有线 adb 验证通过后才做 adb forward。
- 手机策略保存在应用私有 SharedPreferences，卸载/清除数据后丢失，回退默认；更新 APK 覆盖安装是否保留 SharedPreferences 取决于安装方式（本轮先装后推，默认值重新推送过）。策略默认值最终恢复为 typeWaitMs=800 等默认值。
- `typeWaitMs` 探针测试在 NekoLink 首页进行（无编辑框，不会输入到其他应用或改动数据）。
- 强迫停止/重启 App 会触发 HyperOS 关闭无障碍，需要重新打开；与热策略本身无关。
- 文档 README/DETAIL 已更新到手机 v1.0.8；旧 APK 1.0.7 和源码备份仍在 dist/backups。
- 回滚手机热策略：把 `backups/phone-policy-default.json` 恢复到 `data/phone-policy.json` 并运行 hot-update.ps1；回滚 APK 可手动装回 dist\NekoLink-1.0.7.apk（但 v1.0.7 不支持手机端热策略，只支持电脑插件热层）。
