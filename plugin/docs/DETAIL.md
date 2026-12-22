# NekoLink 插件说明（neko-link v1.1.4）

完整英文说明见仓库根目录 `README.md`；这里是给 DSH 使用者的简明中文补充。

## 组成

- 手机端 NekoLink v1.0.8：Android 前台服务 + 无障碍服务，提供带 `X-Neko-Token` 的局域网 HTTP 接口；UDP 48621 返回带 nonce/HMAC 的发现响应。
- DSH Host 插件 `neko-link` v1.1.4：注册 `phone_status`、`phone_tree`、`phone_act`、`phone_shot`、`phone_apps`、`phone_script` 六个工具。插件只使用 Node 内置模块，无 `npm install` 依赖。

## 安装与配置

1. 在手机安装 `dist/NekoLink-1.0.8.apk`，打开 App、允许通知并开启无障碍。
2. 没有 Root 的手机还要允许「显示悬浮窗」；小米/红米/HyperOS 还需要在 应用信息 → 其他权限 中允许「后台弹出界面」（MIUI app-op 10021）。手动覆盖升级后这两项可能被重置，需要重新允许。
3. 将 App 首页显示的地址、令牌，以及 `phone_status`/插件状态里的设备 id 写入本地 `data/devices.json`（从 `data/devices.example.json` 复制修改，切勿提交真实 token）。`serial` 只在有线热更新脚本中使用，可填你的 USB adb 序列号。
4. 将 `plugin/` 文件夹作为本地 DSH bundle 安装到你的 DSH profile，并启用 `neko-link`。修改 `plugin/index.js` 后重载插件。
5. 可选环境变量：`NEKO_LINK_DATA_DIR` 指定数据目录（默认 `<repo>/data`）；`NEKO_LINK_SHOT_DIR` 指定截图保存目录（默认系统临时目录下 `neko-link-shots`）。

## 使用建议

1. 不确定状态先 `phone_status`；电量、亮屏/锁屏、前台、能力位都会列出来。
2. 优先 `phone_tree`（可加 `onlyClickable`/`onlyEditable`/`contains`/`max`）读取精简控件树，再用 `phone_act tap/longpress` 的 `index` 或 `text` 操作。
3. `type` 默认覆盖输入框，`replace:false` 追加；`enter:true` 时若输入法未确认回车会明确返回提示。`clipboardFallback` 默认关闭，只在需要时打开。
4. 等界面变化用 `wait_for`，别一直固定 `wait`。失败错误码包括 `NO_FOCUS_INPUT`、`ROOT_UNAVAILABLE`、`SCROLL_FAILED`、`BACKGROUND_START_BLOCKED`、`ACCESSIBILITY_DISCONNECTED`、`TIMEOUT`、`SCREEN_LOCKED` 等。
5. `phone_script` v1.1.4 起由插件逐步调用手机单步接口，插件控制整批预算、停止条件和末步等待；不再把整批脚本交给手机。`phone_status` 首行显示热策略是否已批准。
6. 截图只在必要时用 `phone_shot`（建议 jpeg+quality 省空间），返回真实屏幕尺寸、图片尺寸、偏移、缩放比；crop 越界会返回 400 INVALID_PARAM。
7. 发现只接受 id 精确匹配、nonce 一致、HMAC-SHA256 通过的响应；请确保 `devices.json` 中的 `id` 与 `token` 正确。

## 热策略（本地、仅 USB 批准）

- 电脑侧编排策略在 `data/policy.json`：整批预算、末步 settle、type 重试窗口等；插件只有在 `data/policy.approved.json` 的 SHA-256 与策略文件完全一致时才采用，否则使用内置默认。
- 手机侧策略在 `data/phone-policy.json`：`launchSettleMs`、`typeWaitMs`、`typeRetryIntervalMs`、`scriptEndSettleMs`；由 App v1.0.8 的 `HotPolicy` 热加载并持久化。
- 更新命令：`powershell -NoProfile -ExecutionPolicy Bypass -File scripts\hot-update.ps1 -Device phone`（把 `phone` 换成你的设备 key）。
- 脚本先校验有线 adb（`serial` 无冒号、state=device、`persist.sys.usb.config` 含 `adb`），再通过 `adb forward tcp:48622 tcp:48621` 把 `phone-policy.json` POST 到 `http://127.0.0.1:48622/v1/hot/policy`（令牌鉴权，手机只接受回环来源；局域网请求返回 `403 LOCAL_ONLY`）。推送失败时不会更新电脑侧批准戳；成功后输出 host/phone 策略的 SHA-256。
- 全程不联网、不 OTA，不向手机下发可执行代码。核心权限/无障碍/传输/能力变更仍需重新安装 APK。

## 已知边界

- HTTP 局域网明文，没有 TLS，只用于可信网络，不要映射公网。
- Root 路径的长期稳定性未充分验证；Root 子进程后代回收仍可改进。
- HTTP 独立写超时尚未实现；读取已有绝对截止时间和有界线程池。
- 小米/红米/HyperOS 等厂商的后台权限与无障碍行为存在差异；K90 长时间保活、锁屏唤醒、重启自启未完成稳定性验收。
- WebView、Canvas 或微信等不暴露无障碍节点的界面只能走截图/坐标兜底。
- 手机侧热更新只覆盖声明式等待参数，不能热修补任意核心逻辑。

## 安全

令牌相当于手机控制密码，只保存在本地 `data/devices.json`（已 `.gitignore`）。不要提交真实设备配置、keystore 或签名口令。发布包自 v1.0.4 起关闭 debuggable 且不在日志输出 token；不要将真实日志或含令牌的截图发到 issue 中。许可证为 MIT。
