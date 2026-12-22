# NekoLink 交接 · 2026-12-22 21:14（v1.0.4 / 插件 v1.1.2：审查 bug 修复）

## 需求与范围

主人看了两个只读子代理的审查结果后说「先修 bug」。本轮只修 bug，不加新功能。目标是尽量把 H/M/L 全部收掉；无法在无 Root 的 Note12 上实测的 Root 路径标注为静态审查/未真机验证。

## 版本与产物

- 手机端 NekoLink v1.0.4，versionCode 5，minSdk 26 / targetSdk 34。
- 插件 neko-link v1.1.2。
- APK：`<repo>\dist\NekoLink-1.0.4.apk`，61,995 字节，SHA256 `F5767EEF0C5071C5EDD29A4E7D1E2D2A908968953F332CC870946C21A0B67377`。
- 修复前源码备份：`<repo>\backups\pre-v1.0.4-20261222.zip`（53,885 字节，含 android/src、Manifest、plugin/index.js、package.json、DETAIL、build.ps1、README）。
- 旧 APK 1.0.3 / 1.0.2 / 1.0.1 / 1.0.0 仍在 dist 留档供回滚。
- Note12 已覆盖安装 v1.0.4，数据保留；插件已热重载并显示 v1.1.2。

## 修复清单

### High

**H1 phone_script 无整批截止时间 / 取消**
- 根因：服务端 runScript 对 50 步无总 deadline；waitFor 吞掉 InterruptedException；插件最多 180s abort 后先放设备锁，且 waitFor timeout（30s）和 shell 等阻塞调用可叠加超过客户端预算。
- 修复（LinkHttpServer.java）：
  - 新增每请求 ThreadLocal 单调时钟 Deadline；`/v1/act` 读取 `deadlineMs`（1000~180000ms），runScript 每一步前检查，过期返回 TIMEOUT 且不执行后续步骤。
  - `wait` 若所需时长超过剩余预算直接 TIMEOUT 不睡眠；`wait_for` 把轮询超时截到剩余预算，每轮/睡眠检查中断和服务 running；InterruptedException 立即返回 CANCELLED 并恢复中断位。
  - shell/root/按键/launch 的 Root 调用超时取各自上限与剩余预算的较小值；RootManager 中断/超时标记并强制结束直接子进程，不再吞中断。
  - 服务 close 时保存活动 socket 集合并全部关闭，线程池 shutdownNow 中断正在执行的脚本。
  - runScript 返回的 steps 只包含已尝试步骤，`executed` 沿用旧语义：失败的那一步也计入 attempted/executed，`failedAt` 指出失败下标。
- 修复（plugin/index.js）：
  - toolScript 计算整批 budget（15s~175s），请求体带 `deadlineMs: budget`，HTTP abort 超时设 budget+3000ms，保证服务端先硬截止、客户端后超时。
  - api AbortError 设 `code='CLIENT_TIMEOUT'`；若仍发生客户端超时，toolScript 不再假装成功，明确返回「script 结果未知，手机端已按整批截止时间停止，请先用 phone_status 确认」。
  - toolAct 同样带 `deadlineMs=timeout-1000`。
- 实测（Note12 真机）：直连 POST script，`deadlineMs=1000`，steps = wait700 + wait700 + wait100 → 764ms 返回 ok=false，executed=2、failedAt=1、steps 长度 2、第 2 步 TIMEOUT，第 3 步未执行。

**H2 Root 被撤销后 granted 缓存不降级**
- 根因：granted 只在 check/refresh 更新，exec 只读缓存；撤销后 shell 仍走 su 失败不回退，status/UI 显示旧授权。
- 修复（RootManager.java）：
  - 增加 checkedAt 与 10s TTL；`check(false)` 过期自动重探 su `id`；status 和首页后台刷新走 `check(false)`。
  - 任何 root 命令失败（非超时/非中断）立即 `probe(3500)`：若不再 uid=0 则 granted=false 并标记 rootLost。
  - 新增 `execShell`：优先 root，若 root 命令失败且已确认授权失效，自动以 `/system/bin/sh`（应用 uid）重跑同一命令，返回 `fellBackFromRoot=true`。
  - 超时改用 `destroy()` + `destroyForcibly()`，并处理 InterruptedException。
- 插件 shell 成功文本会附「Root 已失效，已回退到应用身份执行」，script 摘要同理。
- 实测：Note12 当前 Root 未授权，`phone_act shell id` 返回 exit=0、usedRoot=false、uid=10302(u0_a302)；状态显示 Root未授权。**Root 运行中撤销的跳变未真机验证**（主人已撤销 Root，本轮未重新申请授权），仅静态核对与 app-uid 路径实测。

### Medium

- **M1 亮屏锁显式/自动互相覆盖**：AwakeKeeper 拆分 autoUntil / explicitUntil，单把 wake lock 取较晚截止；`touch` 只更新 autoUntil、不缩短显式保持；`setAuto(false)` 只清 autoUntil；`release()` 才两者全清；`isHeld/remainingMs` 按逻辑截止判断。首页状态卡优先显示 isHeld，再判断 auto 关闭。
  - 实测：显式 keep_awake 90000ms → 通过 GET /v1/tree?max=2 触发自动 touch → status 仍 held=true、remaining=89939ms（未降成 60s）；enabled=false 后 held=false。status/act 正常。
- **M2 scroll 静默滚错列表**：指定 index 时按快照文字/描述/rid/class/rect 在当前树找到真实节点，仅允许该节点或其可滚动祖先，找不到返回 SCROLL_FAILED；坐标模式只选真正包含该点的可滚动容器，无则失败；无 index 无坐标才允许最大可滚容器兜底。非法/负/非整数 index、index 与坐标同传均 INVALID_PARAM；非有限坐标拒绝。
  - 实测：`phone_act scroll direction=down index=9999` → 失败 SCROLL_FAILED，未滚动。
- **M3 手势固定等 3500ms**：dispatchAndWait 改为等待 `durationMs+2000ms`；中断返回 interrupted。swipe 只在系统明确 rejected/error 时才走 scroll_action 兜底，timeout/cancel 不再并发二次滚动。
- **M4 type enter 不检查返回值**：inputText 记录 ACTION_IME_ENTER 的 boolean，返回 `OK:len:method:enter_ok` 或 `enter_failed`。服务端 ok 仍表示文字写入成功，另回 `enterTriggered:false` + warning；插件显示「已写入，但输入法未确认回车」而不是谎称已触发。未在真机对具体输入法做回车实测。
- **M5 UDP 发现可伪造诱导外发 token**：协议升级为 `NEKOLINK_DISCOVER <version> <nonce>`；DiscoveryResponder 回复带 nonce 和 `HMAC-SHA256(token, nonce + "|" + id)`；插件用 node:crypto 校验 id 精确一致、nonce 与本次探测一致、auth 64 hex 且 timingSafeEqual。匹配不再使用 model/device，设备必须配置 id+token。只有 HMAC 通过后才带 token 请求并更新 host。
  - 实测：Node 真机 UDP 收包验证 HMAC 成功；插件 v1.1.2 能被加载运行。未强制断开直连去触发插件自动改 host，但该代码路径已静态核对。
- **M6 未认证 HTTP 资源耗尽**：cachedThreadPool 改为 ThreadPoolExecutor(4~8 workers, 有界队列 16, AbortPolicy)，拒绝时关 socket；跟踪活动 socket，close 全部关闭。请求头/请求体使用固定缓冲（头最多 32KB），整个头读取 5s 绝对截止、整个 body 读取 5s 绝对截止，慢读不再重置预算；Content-Length 非法 400、>2MB 413、不完整 body 400、超时 SocketTimeoutException/HttpError 408；异常不再把内部消息回给客户端。
  - 部分完成：Java 传统 Socket 没有独立写超时；当前响应 JSON 很小，大响应（截图）需 token。未单独实现写截止，记为残余风险。
- **M7 Root 回退 monkey 包名注入**：launch 先按 `[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+` 严格校验 package，才允许 getLaunchIntentForPackage/Root monkey。实测 `package="com.example.app; id"` → INVALID_PARAM，未启动也未执行命令。
- **M8 token 明文 logcat + debuggable**：LinkService.logConfig、MainActivity.logConfig 删除 token 字段；AndroidManifest 移除 `android:debuggable="true"`。验证：aapt2 dump manifest 无 debuggable，versionName=1.0.4/versionCode=5；更新启动后抓 800 行 logcat 不含设备 token（只输出布尔检查，不打印 token）；dumpsys package 显示 v1.0.4。
- **M9 saveConfig 固定 .tmp 无锁**：插件增加 CONFIG_LOCK，用 withDeviceLock 串行读改写；持久化统一走 persistDeviceUpdate(key, patch, expectedToken)，重新读盘、token 已变则放弃覆盖、只合并 host/port；临时文件名带 pid+时间戳+随机 hex，失败清理。
  - 未做高并发压测；代码静态核对。旧固定 `.tmp` 不再使用。
- **M10 明文 HTTP 监听 0.0.0.0**：按已知取舍保留局域网明文（不做 TLS/接口白名单），已在 README/DETAIL 明确「仅可信 Wi-Fi、不要公网映射」。未修，属于接受的风险。

### Low

- **L1 wakeup/power 被锁屏门禁误拦**：key=wakeup/wake/power 不再先被统一 SCREEN_LOCKED 拦截，有 Root 时可直接发送 keyevent 224/26；其他 mutating 动作仍需解锁。Root 未授权时实测无法验证点亮，逻辑静态核对。
- **L2 accessibility settings 单引号拼接**：LinkService 新增 shellQuote，把值中 `'` 转义为 `'\''` 后再交给 su settings put。Root 路径未真机实测。
- **L3 crop 越界静默裁小**：改为严格校验整数、cx/cy≥0、cw/ch>0、右下角不超原始位图宽高；越界 400 INVALID_PARAM。实测 `phone_shot crop=99999,0,10,10` → 失败 INVALID_PARAM「crop 超出截图范围或格式不对」。offset 仍为原始图片内像素。
- **L4 深度截断不标 truncated / 提前 break 未 recycle**：depth≥60 且还有子节点时置 truncated=true；达到节点上限或 4000 visited 时回收当前节点与栈内节点。未针对超深树真机造例。
- **L5 非法参数/大 body 返回 500 内部信息**：JSON 解析失败 400 INVALID_PARAM；未知异常只回「服务器内部错误」；超大 body 413；慢头/慢体 408；非法 Content-Length/查询编码 400；坐标/滚动 index 等 finite/整数校验。保留已知业务错误码。实测 malformed JSON 400、oversized 413、slow header 5306ms 回 408，均含 JSON error。
- **L6 Root 命令超时后代残留**：本轮只做到阻塞等待有界 + destroy/destroyForcibly 直接进程；Android 无 psutil 式进程组管理，su/sh 的子进程未保证全回收，记为部分修复/残余风险。
- **L7 文档版本残留**：README、plugin/DETAIL 更新到 v1.0.4 / 插件 v1.1.2、安装 APK 名称、发现协议、安全说明；新版本号单一来源仍在各文件手工同步（AppConfig/Manifest/build.ps1/plugin package/index VERSION），尚未引入构建时自动注入。

## 回归测试

新增 `<repo>\tests\http-regression.mjs`，直接读 devices.json（不打印 token）。命令：

```
<home>\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\node\bin\node.exe <repo>\tests\http-regression.mjs note12
```

最终结果 **15/15 PASS**：
- ping 公共接口 version=1.0.4 且 id 匹配；缺 token/错 token 均 401。
- malformed JSON 400 INVALID_PARAM；Content-Length 超限 413；慢请求头约 5.3s 收到 408。
- script 整批截止：700ms 第一步成功、第二步因预算不足 TIMEOUT、第三步未执行，764ms 返回。
- status ok；无 Root 时 shell 以 app uid 执行（usedRoot=false，非 uid=0）；恶意 package 被拒。
- 显式 keep_awake 90s 获取后 remaining≈90s；自动 touch 后仍≈89.9s，不被缩短；enabled=false 释放。
- UDP 发现回复 nonce 一致且 HMAC 用设备 token 验证通过。

插件工具实测（热重载后）：
- `phone_status` 首行显示「NekoLink 插件 v1.1.2」，设备在线 v1.0.4、无障碍可用、Root未授权、屏幕亮。
- `phone_act shell id` 成功走应用 uid；`phone_act scroll index=9999` SCROLL_FAILED；`phone_shot crop=99999,...` INVALID_PARAM；`phone_script` 三步含 root_check 正常逐步返回、失败即停并带当前前台。

## 改动文件

- android/src/com/neko/link/LinkHttpServer.java（Deadline、有界线程池/绝对读超时、JSON/HTTP 错误映射、scroll/手势/enter/launch/shell/wait/wait_for/runScript/crop/status）
- android/src/com/neko/link/NekoAccessibilityService.java（scan truncated+recycle、手势等待、scroll 定位、enter 返回值）
- android/src/com/neko/link/AwakeKeeper.java（auto/explicit 分离与统一 wakelock 管理）
- android/src/com/neko/link/RootManager.java（TTL、失败重探、shell app-uid 回退、destroyForcibly）
- android/src/com/neko/link/DiscoveryResponder.java（nonce/HMAC）
- android/src/com/neko/link/LinkService.java（去 token 日志、settings 单引号转义）
- android/src/com/neko/link/MainActivity.java（去 token 日志、后台 root 重探、保持亮屏 UI 优先级）
- android/src/com/neko/link/AppConfig.java（VERSION 1.0.4）
- android/AndroidManifest.xml（versionCode 5 / versionName 1.0.4 / 移除 debuggable）
- scripts/build.ps1（输出 NekoLink-1.0.4.apk）
- plugin/index.js、plugin/package.json、plugin/docs/DETAIL.md、README.md
- tests/http-regression.mjs（新增）
- reviews/bugfix-v1.0.4-20261222.md（本报告）

## F 盘同步

- 本报告复制到 `<handoff>\交接-20261222-2114.md`
- APK 复制到 `<handoff>\迭代产物\NekoLink-1.0.4.apk`
- 源码/插件/测试/README/DETAIL/build.ps1 同步到 `<handoff>\迭代产物\neko-link\`
- 更新 `<handoff>\清单.txt` 为 21:14 最新，前序 2100/2055/2050/2009 保留。

## 回滚与上机 SOP

- 回滚手机：`adb -s <note12-serial> install --no-incremental -r <repo>\dist\NekoLink-1.0.3.apk`（旧签名一致，数据保留）。注意：v1.1.2 插件的新版 HMAC 发现不兼容旧 App 的无 nonce 回复；直接连接仍可用，若要完整回滚需同时恢复备份 zip 中的旧 plugin/index.js 并重载插件。
- 重新构建：`powershell -NoProfile -ExecutionPolicy Bypass -File <repo>\scripts\build.ps1`。
- 装包：先设 `$env:TEMP='<archive>\adb-tmp'; $env:TMP=$env:TEMP`，`adb -s <note12-serial> install --no-incremental -r <repo>\dist\NekoLink-1.0.4.apk`，再 `adb -s <note12-serial> shell am start -W -n com.neko.link/.MainActivity`。
- 重载插件：`plugin_manager set_plugin target:"include:neko-link" enabled:true`。

## 未完成 / 残余风险

1. K90 Ultra / HyperOS 仍未安装验证（原 P0 待办）。
2. Root 撤销瞬间的 H2 真机场景没有复现（当前未授权）；app-uid shell 实测通过。
3. M6 写超时未做；M10 明文局域网监听保留并文档声明。
4. L6 后代进程不保证全清理；L1/L2 Root 路径、L4 超深树、M4 具体输入法回车、M9 并发写仅静态核对或部分实测。
5. 版本号仍分布在多处手工同步，未做单一来源注入。
6. 下一步可做 K90 验收与安全/省 token 功能（wait_for 直接回 idx 等），等主人拍板。
