# NekoLink 子代理审查报告（2026-12-22）

审查对象：<repo>（手机端 v1.0.3 + 插件 v1.1.1）。两个子代理均只读源码，未修改文件、未运行 adb / 手机控制工具、未读取或输出设备 token、未读取 data/devices.json。

- bug-auditor：静态 bug / 安全 / 兼容性审计
- feature-planner：新功能与改进建议

---

## 一、Bug 审计（bug-auditor）

**Blocker：无。** 未发现无需认证即可控制手机、必然启动崩溃或必然数据损坏的问题。

### High（建议优先修）

**H1. phone_script 无整批截止时间，客户端超时后手机可能继续执行**
- 位置：LinkHttpServer.java:908-968 runScript、818-887 waitFor；index.js:513-516 toolScript；LinkService.java:60-65。
- 场景：脚本含多个 30s wait_for 或 shell/wait/root 回退 launch，总时长可能超过插件 180s 上限。客户端 abort 后 withDeviceLock 释放，下一请求可能与仍在跑的服务端脚本交错点按；waitFor 捕获 InterruptedException 后继续轮询，服务停止也停不掉。
- 修复建议：请求带 deadlineMs，每步及 wait_for 每轮检查；InterruptedException 立即退出；关闭服务时关闭活动 socket/中断批量任务；客户端超时后不要提前释放锁并标注结果未知。

**H2. Root 被撤销后 granted 缓存仍为 true，不自动降级**
- 位置：RootManager.java:9-10、23-39；LinkHttpServer.java:288-300、757-761。
- 场景：服务运行中撤销 Root（或 su 后续拒绝），granted 只在 check/refresh 更新；exec 只读缓存。之后 shell 仍走 su 报 COMMAND_FAILED，不再退回 app uid；root 截图/启动兜底失败；status/UI 仍显示已授权。
- 修复建议：任何 su 失败/拒绝时失效 granted 并重新探测；shell 在 Root 失败时回退 /system/bin/sh；status 不要长期依赖旧缓存宣称 Root。

### Medium

- **M1 AwakeKeeper 显式保持会被自动保持覆盖/缩短**：AwakeKeeper.java:37-59、63-78；MainActivity.java:469-479；LinkHttpServer.java:796-812。先 keep_awake timeoutMs=600000，再 phone_tree 会被 touch() 重拿成 60s；关闭自动开关 setAuto(false) 会无脑释放显式锁，UI 也显示已关闭。修复：分开 autoDeadline / explicitDeadline，touch 只续到不超过当前较长截止；setAuto(false) 只取消 auto；UI 优先 isHeld()。
- **M2 scroll 指定 index/坐标找不到可滚控件时静默滚错列表**：NekoAccessibilityService.java:330-376。best==null 仍回退 largest；指定 index 在 last 不存在等同于未指定。修复：指定 index 只允许该节点或其可滚动祖先；坐标模式必须 pointInside；否则返回 SCROLL_FAILED，不要用 largest 兜底。
- **M3 手势回调固定等 3500ms，但 swipe 允许 5000ms**：NekoAccessibilityService.java:298-328；LinkHttpServer.java:603-626。长 swipe 被误判 timeout，随后又并发 scrollByAction，可能双重滚动；横向 swipe 永远报错但手势稍后完成。修复：等待 durationMs+1500~2000ms；timeout 不要立刻并发兜底。
- **M4 type enter=true 不检查 ACTION_IME_ENTER 返回值**：NekoAccessibilityService.java:488-494；LinkHttpServer.java:642-661；index.js:397-401。IME 不支持时仍返回 OK 并宣称已触发回车。修复：记录 performAction 返回值，失败返回独立状态，插件只在确认后显示已触发。
- **M5 UDP 发现无认证，可被伪造响应诱导发 token**：index.js:70-78、160-167、184-194；LinkHttpServer.java:101-112。按 id 或 model/device 匹配后先改 host 保存，再带 token 请求；即使失败 token 已外发且配置被污染。修复：发现响应带 nonce/HMAC（共享 token 派生）或用不带 token 的 /v1/ping 核对 id 后才保存 host；不要仅凭 model/device 自动改 host。
- **M6 未认证 HTTP 资源耗尽**：LinkHttpServer.java:57、70-82、93-142、163-174。无界 cachedThreadPool；单次 read 超时会被慢速字节不断重置；头部每字节 hb.toByteArray() O(n²)；无写超时。修复：有界线程池/最大连接数、整段请求头绝对截止时间、固定缓冲解析、写超时、关闭服务时关闭活动 socket。
- **M7 Root 回退 monkey 拼接 package 未校验**：LinkHttpServer.java:719-750（746）；RootManager.java:41-49。package 可含 shell 分隔符在 root 下注入（同 token 本可调 shell，但属参数注入/权限边界绕过）。修复：严格包名正则白名单，或改用不含 shell 的方案。
- **M8 token 明文写 logcat，APK debuggable=true**：LinkService.java:101-116（109）；MainActivity.java:415-427（423）；AndroidManifest.xml:26-28。任何 adb/bugreport 可拿到长期令牌。修复：移除 token 日志；发布构建 debuggable=false；调试需要时单独 debug variant。
- **M9 saveConfig 固定 .tmp 无锁**：index.js:44-49、169-200、243-265。并发工具调用可能互相覆盖配置或 rename ENOENT。修复：配置读改写/写盘用同一 Promise 锁，临时文件名唯一，写前重新读盘合并目标设备。
- **M10 明文 HTTP 监听 0.0.0.0（已知取舍）**：LinkHttpServer.java:70-75；README。token 明文可被同 LAN 嗅探/ARP 中间人；0.0.0.0 覆盖 USB tether/热点等所有接口。修复：可信接口白名单/前置 TLS 或隧道+轮换令牌；若接受则明确标为已接受风险。

### Low（摘要）

- **L1 key=wakeup/power 被统一锁屏门禁挡**：LinkHttpServer.java:555-560、684-708；有 Root 也无法用 wakeup 亮屏。
- **L2 tryEnableAccessibilityViaRoot 单引号拼接 settings 值**：LinkService.java:118-127；值含单引号会破坏引号/命令注入面。需安全转义。
- **L3 screenshot crop 部分越界被静默裁小**，不返回 400；scale≠1 时 offset 是原图坐标不是屏幕坐标。LinkHttpServer.java:994-1008。
- **L4 深度 60 静默截断不置 truncated；提前 break 未 recycle 当前/栈内节点**。NekoAccessibilityService.java:144-170。
- **L5 非法参数/超大 body 返回 500+内部异常文本而非 400/413+规范错误码**：LinkHttpServer.java:137-138、181-212、456、581-590；optDouble 得到 NaN 也会 500。
- **L6 Root 命令超时只 destroy() 直接进程，后代可能残留**：RootManager.java:59-91。
- **L7 文档/版本残留**：README/DETAIL 还写 1.0.1/1.1.0 等旧版本，容易误读为当前已验证范围。

### 不确定（需真机/运行时）

- K90 Ultra/HyperOS 后台启动仅凭 SYSTEM_ALERT_WINDOW 是否够、FGS 保活、无障碍回收、锁屏/亮屏/wake lock/截图实际表现。
- Android 15/16 BOOT_COMPLETED 下的 FGS 限制（当前 targetSdk 34）。
- 当前 Root 管理器 su 行为与超时子进程回收（Note 12 已撤销 Root）。
- 锁屏/安全窗口/多屏 takeScreenshot；caps.screenshot 目前偏乐观。
- Windows UDP 广播异步 error 是否导致发现提前结束（index.js:68-69）。
- 剪贴板回退能否 setPrimaryClip/ACTION_PASTE 及其追加/替换语义。
- 跨进程/DSH 取消语义：锁只在单 Host 进程内；工具取消时服务端脚本未必停止。

### 子代理建议 Top 3 先修

1. H1 script 截止时间与取消/锁生命周期。
2. M1 AwakeKeeper 显式/自动保持分离。
3. H2 Root 失效自动降级。

---

## 二、新功能与改进建议（feature-planner）

**方向：省 token / 少轮次 / 稳定 / 安全。不建议为每个小功能加新工具（schema 每轮固定成本），优先在现有 phone_act/phone_script 扩动作和参数。**

| 优先级 | 建议 | 工作量 | 要点 |
| --- | --- | --- | --- |
| P0 | K90 Ultra / HyperOS 真机验收基线 | 小 | 安装 1.0.3、补 devices.json；按冒烟清单跑 status/tree/apps/launch/type/swipe/scroll/shot/keep_awake/保活/无 Root 错误码，沉淀回归用例 |
| P0 | 安全加固第一批 | 小-中 | 去掉 token 日志、首页默认遮罩+显示切换、重置令牌入口；UDP 发现加 nonce/HMAC 或先 ping 验 id 不凭 model/device 改 host；旧 token 立即 401 |
| P1 | 语义化定位 + 一步操作 + 快照新鲜度 | 中 | tap text 精确优先→不可点向上找可点祖先→歧义返回 AMBIGUOUS_TARGET 不点；支持 rid；tree 返回 ts，act 校验 snapshotTs/expectPackage，过期/换前台返回 STALE_TARGET；统一 click 别名 |
| P1 | wait_for 命中直接返回可点节点 + wait_stable | 小-中 | 命中时 saveLast=true 并回 idx/文字/rid/中心；observe after 也 saveLast；新增 wait_stable 轮询连续稳定后返回 |
| P1 | 失败自诊断包 | 小-中 | script 失败附当时前台紧凑控件摘要（≤15 节点）；可选 onFailShot 默认关；act 失败同摘要；区分 SCREEN_LOCKED 原因 |
| P1 | 全窗口读屏 + 输入可靠性 | 中 | root 为空或 allWindows 时遍历 getWindows 各窗并标来源；type 回退保存/恢复剪贴板、写后校验文本一致、返回实际控件；requireFocus 可选 |
| P1-P2 | 多设备管理打磨 | 小-中 | phone_status 并行探测、resolveDevice 先直接请求失败再发现、发现仅 id 精确匹配、status 显示默认设备与能力差异 |
| P2 | 视觉兜底（grid 截图/归一化坐标） | 中 | phone_shot grid 叠加网格；支持归一化坐标、双击/多段手势；不加 OCR/ML 重型依赖 |
| P2 | 通知与自动化 | 小-中 | script 可选 notify=true 完成/失败通知；无障碍断开通知；定时用 DSH 调度，不自造手机调度器，不公网穿透 |
| P2 | 参数化任务模板 | 中 | 工作区 JSON 模板（name/params/steps）复用 phone_script，依赖语义定位与等待；不做纯坐标录制 |
| P2 | 奶油猫咖 UI 增量 | 小-中 | 令牌遮罩/显示切换、复制配对信息（nekolink://pair?...）、权限体检卡、最近被控时间/最近错误；不改整体风格 |
| P2 | 打包与可移植性 | 中 | release 构建 debuggable=false、keystore 移出公开仓库、插件路径可配置、版本单一来源+CHANGELOG+SHA256 |

### 路线建议

- **v1.0.4 / v1.1 稳与安**：K90 验收基线 + 安全加固 + wait_for 直接返回可点节点 + 失败诊断 + click/歧义小修 + 文档版本统一。
- **v1.2 省与准**：完整语义定位与快照新鲜度 + 全窗口与输入校验 + 多设备打磨 + 配对码/权限体检。
- **v2.0 能力边界**：视觉 grid 兜底 + 通知自动化 + 参数任务模板 + 发布工程。

### 不该做/避免臃肿

- 不要每个小功能都加新工具（schema 固定 token 成本）；可精简 phone_script 重复 stepProps 描述。
- 不要手机端独立调度器、云中转、公网穿透（破坏局域网可信模型的边界）。
- 不要把 Root 变必需，不做游戏注入/越权。
- 不要首批引入重型 OCR/ML 或自研 QR 库。
- 不要纯坐标录制回放/全屏像素回归。
- 不要重写网络层（HTTP 短连接够用）。

---

## 三、下一步建议（给主人拍板）

1. 若先修 bug：建议拿 **H1 + M1 + H2 + M8（token 日志）** 作为第一批热修，风险低、收益直接。
2. 若先做功能：K90 真机验收是所有新功能的前提；其次做 wait_for 返回可点 idx 与语义定位，最省日常 token。
3. 子代理本轮只读，没有改动源码；等主人指方向再动手。
