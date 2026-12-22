# NekoLink K90 Ultra 验收报告（2026-12-22）

## 结论

K90 Ultra（warsaw / M332BF / serial <k90-serial> / Android 16 / SDK 36 / OS3.0.305.0.WHPCNXM）已完成 NekoLink v1.0.7 + 插件 v1.1.3 的真机冒烟验收。设备 id `<k90-id>`，地址 `192.0.2.10:48621`，配置已写入 `<repo>\data\devices.json` 的 `k90` 条目，原配置备份在 `backups\devices-before-k90-20261222.json`。Note12 配置未改动。

最终 APK：`<repo>\dist\NekoLink-1.0.7.apk`，61,995 字节，SHA256 `167c5814506fd9d28acdc97a5dc0bd5dcf519c7161c8f78c7666d2652fae1f92`，versionCode 8 / versionName 1.0.7，debuggable 关闭。插件 neko-link v1.1.3。

## K90 当前权限与状态

- 通知：POST_NOTIFICATIONS granted=true。
- 无障碍：`com.neko.link/com.neko.link.NekoAccessibilityService` 已启用并连接。
- 标准悬浮窗：`SYSTEM_ALERT_WINDOW = allow`。
- MIUI 后台弹出界面：`MIUIOP(10021) = allow`。
- Root：未授权；测试全程保持仅无障碍模式，不向 SukiSU 授权。
- 最终状态：在线 v1.0.7、无障碍可用、后台启动✓、Root未授权、屏幕亮、1280×2772、前台系统桌面；测试结束把手机留在桌面。

注意：K90 上手动覆盖安装更新包后，MIUI 会清掉 `SYSTEM_ALERT_WINDOW` 与 `MIUIOP(10021)`，无障碍和通知权限保留；安装新版本后需重新允许这两项后台启动权限。

## 实测通过项

1. 安装与配对：adb 直装被 K90 拒绝，手动安装后确认 versionCode/versionName；通过截图本地 Windows OCR（不打印令牌）读取并校验令牌，`/v1/ping` 返回 id `<k90-id>`，`/v1/status` 验证通过后写入配置。
2. `phone_status`：在线、版本、能力位、屏幕/锁屏、前台、电量、保持亮屏状态；HyperOS 后台权限未齐时 `后台启动✗`，补齐后 `✓`。
3. `phone_tree`：设置首页、我的设备页、桌面均可读，截断标记与 `onlyClickable`/`onlyEditable` 正常。
4. `phone_apps`：按中文名「设置」和包名 `com.android.settings` 查询成功。
5. `launch`：配置好 MIUI 后台弹出权限后，从桌面/后台启动设置成功；任务恢复在 `com.xiaomi.account` 页面时也正确判定成功。
6. `tap`：`tap text` 点「我的设备」「搜索系统设置项」「取消」、点「账号、云服务、会员权益等」进入小米账号页均成功，`observe` 返回前台变化与树差异。
7. `type`：设置搜索框 ACTION_SET_TEXT 写入中文「小鱼测试」成功；追加「喵」长度 5，`enter=true` 返回确认触发；delete 键删除末字符并用 wait_for 验证消失。v1.0.7 无等待 10 步脚本里输入「K90回归」成功。
8. `scroll`：设置根页列表、我的设备页均可用 ACTION_SCROLL_FORWARD 滚动，observe 显示内容变化；对当前无滚动容器页面（搜索历史）返回 SCROLL_FAILED，不滚错。
9. `swipe`：在设置页与我的设备页用原生手势滑动成功，无 `scroll_action` 兜底。
10. `phone_shot`：v1.0.4 与 v1.0.7 截图成功，1280×2772 JPEG q60，非空图（v1.0.7 文件 `_archive\phone-shots\k90-20261222-213355-k90-v107-smoke-20261222.jpg`）。
11. `wait_for`：text 出现/消失、rid、package 条件均正常。
12. `keep_awake`：显式保持 90 秒后读树触发自动保持，剩余仍约 86 秒（另一轮 89947ms），未被缩回 60 秒；`enabled=false` 释放成功。
13. `phone_script`：成功链路 10/10（launch→wait_for package→wait_for text→tap→wait_for rid→type→wait_for text→delete→wait_for disappear→home），返回 `current.foreground=com.miui.home`；无 Root 时 `volume_up` 返回 ROOT_UNAVAILABLE 且后续 home 不执行（1/2，卡第 1 步）。
14. 无根路径：`shell id` exit=0、usedRoot=false、uid=10302(u0_a302)；`root_check` 未授权。
15. HTTP/发现回归 `tests/http-regression.mjs k90`：v1.0.7 最终 **15/15 PASS**（ping 1.0.7、401、坏 JSON 400、超大 body 413、慢头 5.26s 408、script deadline 732ms 停、app-uid shell、非法包名拒绝、keep_awake、UDP HMAC 等）。
16. 自检：v1.0.7 APK manifest 无 debuggable；无 FATAL EXCEPTION 日志。

## 本轮遇到并修复的 K90 专属问题

### K1 adb 安装被拒（环境限制，非代码 bug）
- 现象：`adb install --no-incremental -r NekoLink-1.0.4.apk` → `Failure [INSTALL_FAILED_USER_RESTRICTED: Invalid apk]`；K90 自身 `verifier_verify_adb_installs=0`、`install_non_market_apps=1`，但 MIUI 仍限制。
- 处理：主人手动安装成功；之后版本由主人手动覆盖安装。
- 结论：K90 部署需手动安装 APK，属于小米 USB 安装限制，不是 APK 损坏；Android 16 接受 v2/v3 签名。

### K2 uiautomator dump 被首页刷新干扰（测试工具限制）
- 现象：`adb shell uiautomator dump` → `ERROR: could not get idle state`，因为 NekoLink 首页每秒 `updateState()` 刷新文本，无空闲窗口。
- 影响：外部 uiautomator/ADB 自动化取不到控件树，NekoLink 自己的无障碍服务不受影响。
- 处理：本轮用截图+Windows 本地 OCR 读取并验证配对令牌；令牌未打印到输出，临时文件已脱敏。非核心功能缺陷，记录为已知工具限制。

### K3 HyperOS 后台启动还需 MIUI「后台弹出界面」权限（v1.0.5 修复）
- 现象：仅 `SYSTEM_ALERT_WINDOW=allow` 时，从桌面后台 `launch com.android.settings` 失败 `BACKGROUND_START_BLOCKED`；logcat：`MIUILOG- Permission Denied Activity`、`Abort background activity starts from 10339`。`cmd appops get com.neko.link 10021` 为 `ignore`。
- 根因：HyperOS 在标准悬浮窗之外用独立 MIUI app-op 10021 管控后台启动界面。
- 修复：`AppConfig.canBackgroundStart` 在小米/红米设备上反射读取 `checkOpNoThrow(10021, uid, pkg)`，结合 `Settings.canDrawOverlays` 与 Root 判定；`status.capabilities.backgroundStart` 与首页「后台启动」卡按真实状态显示；插件 status 在 false 时提示「后台启动权限未开（小米/红米需允许「后台弹出界面」）」；`launch` 失败信息补充 HyperOS 权限路径。
- 实测：overlay allow + 10021 ignore → status `后台启动✗`，launch 被拦并给提示；把 10021 设为 allow → status `后台启动✓`，从桌面 launch 设置成功。
- 注意：手动更新 APK 后这两项 app-op 会被 MIUI 重置，需要重新允许。

### K4 phone_script 返回的 current 前台过期（v1.0.5 修复）
- 现象：脚本最后一步 `key home` 后立即返回的 `current.foreground.package` 仍为 `com.android.settings`；实测 HyperOS 实际切换约 125ms 内完成，稍后 status 才显示 `com.miui.home`。
- 修复：`runScript` 在全部成功且最后一步为 key/tap/click/longpress/launch 时，最多等待 250ms（受整批 deadline 约束）再取 current。
- 实测：v1.0.5/v1.0.7 单步 `phone_script` 按 Home 后直接返回 `com.miui.home "系统桌面"`；完整 10 步脚本末尾也返回桌面。

### K5 wait_for rid=input 提前命中 + type 焦点未就绪（v1.0.6 修复）
- 现象：设置首页的假搜索条本身有 rid `input`（TextView，不可编辑）。脚本 tap 搜索后 `wait_for rid=input` 立即命中旧节点，紧接着 `type` 返回 `NO_FOCUS_INPUT`，真正搜索 EditText 还未就绪。
- 修复：`NekoAccessibilityService.inputText` 在无 Root 时循环重试查找可编辑焦点节点，最多等待 `min(800ms, 剩余整批预算)`；`LinkHttpServer` 传入预算，保持 H1 截止时间语义。`type` 正常返回后仍支持覆盖/追加/enter 结果。
- 验证：v1.0.6 中的重试函数后续在 v1.0.7 的 10 步脚本里实际输入成功（长度 5）；单独 v1.0.6 测试因 K7 的 tap 打偏未走到真输入，v1.0.7 一并验证。

### K6 launch 恢复任务顶部为其它包时误报被拦（v1.0.6 修复）
- 现象：设置任务上次停在「小米账号」页（`com.xiaomi.account`）时，后台 launch `com.android.settings` 实际已拉起任务并切前台，但旧校验只认前台包等于请求包 `com.android.settings`，1.2 秒后误报 `BACKGROUND_START_BLOCKED`。
- 修复：launch 前记录当前前台包；startActivity 后只要目标包出现或前台包相对启动前发生变化（非空且不同），即判定启动成功。
- 实测：把设置任务停在小米账号页并回桌面，再 launch `com.android.settings` → 成功，observe 显示前台 `com.xiaomi.account "小米账号"`、前台已变化。

### K7 launch 动画未结束就返回，脚本下一步 tap 打偏（v1.0.7 修复）
- 现象：成功判定提前返回时 HyperOS 任务还在启动动画中，同一脚本紧接着按控件坐标 tap「搜索系统设置项」，实际却点进了「小米账号」页，导致 v1.0.6 的 10 步脚本仍失败在 type 前。
- 根因：前台包名变化早于窗口动画/触摸路由稳定。
- 修复：launch 检测到成功后在剩余 budget 内等待 350ms 稳定窗口，再返回；脚本后续步骤与单独 phone_act 都受益。
- 实测：v1.0.7 原 10 步无等待脚本 **10/10 通过**，成功打开搜索、输入「K90回归」、wait_for 命中、delete 后消失、最后回桌面且 current 正确。

## 版本演进

- v1.0.4：最初在 K90 安装的版本，基础功能可用但缺 HyperOS 后台权限识别、脚本 current 稳定、launch 验证与动画稳定等待。
- v1.0.5：K3 + K4 修复（HyperOS app-op 10021 检测/提示、current 250ms settle）。重新安装后 MIUI 清零 overlay/10021，重新允许后复测通过；回归 15/15。
- v1.0.6：K5 + K6 修复（type 800ms 重试、launch 前台变化判定）。发现 K7 启动动画打偏。
- v1.0.7：K7 修复（launch 350ms 稳定等待）。最终验收版本，10 步脚本通过、回归 15/15。

## 未覆盖 / 遗留

- Root 路径在 K90 上未授权、未验证（仅无障碍模式验收）。
- HyperOS 后台保活/被系统回收后的无障碍重连、锁屏/休眠后唤醒与截图、跨重启自启未做长时间稳定性测试；建议后续单独做 30 分钟/过夜保活观测。
- K90 的 `phone_status` 对 Root 仍显示未授权（SukiSU 授权弹窗在 root_check 时会把前台切到安全服务/账号类界面，未授权，验证了无 Root 降级路径）。
- M1 截图/OCR 配对路径仅用于首次配对，文档推荐从 App 首页读取；如需要可后续增加不经 OCR 的配对二维码/复制令牌到 DSH 方式。
- `uiautomator dump` 兼容性限制未改（仅外部工具，不影响插件）。
- 后续如果采用 DSH 的「核心 APK + 非核心热更新」分层，K3~K7 这类策略/时序修复应优先沉到插件热更新层，见讨论。

## 文件与备份

- 当前 APK：`dist\NekoLink-1.0.7.apk`（SHA256 `167c5814...2fae1f92`）
- 设备配置：`data\devices.json`（新增 k90，含 token 不打印）；备份 `backups\devices-before-k90-20261222.json`
- 回归脚本：`tests\http-regression.mjs`
- 历史版本源码备份：`backups\pre-v1.0.4-20261222.zip`；v1.0.5~1.0.7 的各 APK 保留在 dist。
- F 盘同步：`<handoff>\迭代产物\neko-link\`、`迭代产物\NekoLink-1.0.7.apk`、`交接-20261222-K90验收.md`、`清单.txt`。
