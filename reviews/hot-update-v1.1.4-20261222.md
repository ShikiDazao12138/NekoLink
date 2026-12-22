# NekoLink 本地热更新重构（插件 v1.1.4，2026-12-22）

## 起因与决策

主人提出参考 DSH：核心组件必须走 APK 安装更新，细分操作领域应可热更新，让非核心 bug 不必反复重装 APK；随后明确要求：**不走外网，只在有线连接时由 neko 在本地更新**。本轮按此实现，APK 保持 v1.0.7 不变，只改本机 DSH 插件和本地策略；K90 全程保持连接的数据线作为策略批准闸门。

## 分层边界

- **冷层（NekoLink APK，保持 v1.0.7 / versionCode 8）**：权限、无障碍服务、HTTP/鉴权/HMAC、Root、截图、wake lock、前台服务、开机自启等系统引擎能力；本轮未重新构建或安装 APK。
- **热层（DSH 插件 v1.1.4）**：`phone_script` 的逐步编排、整批预算、失败即停、last-step settle、type 重试策略、结果汇总；不再把整批 `action=script` 交给手机服务端执行。
- **热层（data/policy.json）**：只存声明式数值/动作列表，不含可执行代码；由插件每次 `phone_script` 调用时读取。手机端不接收/不执行任何网络下发的动态代码。
- **无外网**：无 OTA、无云端配置、无互联网请求；所有改动都在本机工作区。

## 改动文件

1. `plugin/index.js`（v1.1.4）
   - 新增 `POLICY_FILE`、`POLICY_STAMP_FILE`；`defaultPolicy()`、`normalizePolicy()`、`loadPolicy()`：读取 `data/policy.json`，对数值范围做白名单归一化；仅当 `data/policy.approved.json` 的 `policySha256` 与策略文件文本 SHA-256 完全一致才采用，否则退回内置默认策略。
   - 新增 `toolScript` 热编排实现：`buildScriptStep` 校验并归一 step；`estimateStepMs` 估整批预算；`callStep` 逐步 POST `/v1/act`，每步设置 `deadlineMs=min(剩余预算,180s)` 和 `timeout=deadlineMs+clientGrace`；`type` 在策略允许时对 `NO_FOCUS_INPUT` 重试；`endSettleMs` 在成功后对末步 key/tap/click/longpress/launch 做最多 250ms 稳定等待；`GET /v1/status` 读取 `current`。
   - `phone_script` 不再调用手机 `/v1/act action=script`；仍保持同设备 `withDeviceLock` 串行、最多 50 步、失败即停、步骤结果字段与旧输出兼容。
   - `phone_status` 首行显示「热策略已批准」或「热策略未批准/使用默认」。
   - 更新工具 schema 描述。
2. `plugin/package.json`：version 1.1.4。
3. `data/policy.json`（新增，v1）默认：
   - script: baseBudgetMs=12000, minBudgetMs=15000, maxBudgetMs=175000, clientGraceMs=3000, endSettleMs=250, endSettleActions=[key,tap,click,longpress,launch]
   - actions.launch.settleMs=0（v1.0.7 核心启动已含 350ms 稳定等待）
   - actions.type: retryOn=[NO_FOCUS_INPUT], retryWindowMs=800, retryIntervalMs=120
4. `data/policy.approved.json`（由脚本生成的批准戳，不含令牌）：version=1, policySha256=`e45c60e48f1fb84bd7859f38d116ccef37ce8aaf305da35e75d02fa1c3ba4ef7`, device=k90, serial=<k90-serial>, approvedAt=2026-12-22T21:47:15+08:00。
5. `scripts/hot-update.ps1`（新增，ASCII/UTF-8 无 BOM）：本地 USB 闸门。读取 `data/devices.json` 的串号，要求 `adb devices` 中该串号为 `device`、串号不含 `:`、`persist.sys.usb.config` 含 `adb`，才计算 `policy.json` 文本 SHA-256 并写批准戳；`-CheckOnly` 只验证不写。不访问互联网。
6. `data/devices.json`：给 note12/k90 补 `serial` 字段（<note12-serial> / <k90-serial>），token 未变；`backups/devices-before-k90-20261222.json` 保留旧备份。
7. `README.md`、`plugin/docs/DETAIL.md`：补热更新分层、USB 闸门、v1.1.4 编排说明。
8. `backups/plugin-v1.1.3-before-hot-refactor/`：旧插件 index.js/package.json/DETAIL 备份，供回滚。

## 实测记录（K90，USB 连接）

- 插件热重载：`plugin_manager set_plugin target include:neko-link enabled:true` → applied；`phone_status` 显示「NekoLink 插件 v1.1.4」。
- 闸门正例：未写批准戳时 `phone_status` 显示「热策略未批准/使用默认」；运行 `scripts/hot-update.ps1 -Device k90` → `USB gate OK: device=k90 serial=<k90-serial> policy_sha256=e45c...4ef7 stamp_written=True`；随后 `phone_status` 显示「热策略已批准」。
- 闸门反例 1（哈希不匹配）：把 policy.json 的 endSettleMs 250→260 但不更新批准戳 → `phone_status` 回到「热策略未批准/使用默认」；恢复原文件并重新运行 hot-update 后又显示「热策略已批准」。
- 闸门反例 2（未连接线）：`scripts/hot-update.ps1 -Device note12`（note12 未连接）以 exit=1 拒绝「Wired adb device <note12-serial> is not connected...」，未改动 k90 的批准戳。
- 直接 HTTP/发现回归 `tests/http-regression.mjs k90`：**15/15 PASS**（v1.0.7 APK 未变）。
- 插件 v1.1.4 编排安全脚本：`wait 120 → shell id → wait_for package=com.tencent.mm` → 3/3 成功，current 正常返回。
- 插件 v1.1.4 编排完整 UI 10 步脚本：launch settings → wait_for package → wait_for text 搜索 → tap text → wait_for rid input → type「K90回归」→ wait_for text → delete → wait_for disappear → home → **10/10 成功**，current=`com.miui.home`。
- 失败即停：插件编排 `shell true → key volume_up → wait 5000` → 2/3，第 2 步 ROOT_UNAVAILABLE，第 3 步未执行，current 正常。
- 整个重构过程没有再重装 APK，K90 上仍是 v1.0.7；只热重载了插件。
- 观察：测试间隙 K90 的 `enabled_accessibility_services` 曾被系统/用户侧清空（`containsNeko=False enabled=0`，当时前台为微信），已通过 adb 重新启用后复测全部通过；原因未进一步归因，记录备查。

## 已知边界与后续

- 强制哈希闸门覆盖 `policy.json`；`plugin/index.js` 的代码热重载本身由 neko 按「只有有线连接时才改/重载」的流程执行，DSH 的 `plugin_manager` 未接入我们的 USB 校验钩子。若以后要把插件代码更新也做成强制闸门，需要由本地包装脚本调用 DSH 管理 API 或在加载时校验插件自身哈希。
- 热策略当前主要作用于 `phone_script` 编排与 type 重试；单个 `phone_act` 仍走核心 APK 的固定超时/内部逻辑。后续可把单动作策略也纳入同一 policy。
- 不引入 DEX/JS 动态下发；保持手机端零网络更新、零自动 OTA。
- K90 长时间保活/锁屏/重启、Root 路径仍未验证。
- 若需回滚热层：恢复 `backups/plugin-v1.1.3-before-hot-refactor/index.js` 与 package/DETAIL，重载插件；删除/重命名 policy 不会删除数据，但会使策略退回默认（本轮不执行删除操作）。

## F 盘同步

- 新报告：`<handoff>\交接-20261222-热更新v1.1.4.md`、`迭代产物\neko-link\reviews\hot-update-v1.1.4-20261222.md`
- 同步：`plugin/index.js`、`plugin/package.json`、`plugin/docs/DETAIL.md`、`README.md`、`scripts/hot-update.ps1`、`data/policy.json`、`data/policy.approved.json`、`backups/plugin-v1.1.3-before-hot-refactor/`
- APK 仍为 `迭代产物\NekoLink-1.0.7.apk`（未重编）。
