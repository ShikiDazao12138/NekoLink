/**
 * neko-link — DSH host plugin for controlling paired Android phones over the LAN.
 * The phone side is the NekoLink app (com.neko.link), which exposes a token-protected
 * HTTP API backed by AccessibilityService and optional root.
 */
import dgram from 'node:dgram'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'

export const name = 'neko-link'
export const inject = ['tools']

const PLUGIN_ROOT = path.dirname(fileURLToPath(import.meta.url))
const DATA_DIR = process.env.NEKO_LINK_DATA_DIR
  ? path.resolve(process.env.NEKO_LINK_DATA_DIR)
  : path.resolve(PLUGIN_ROOT, '..', 'data')
const DEVICES_FILE = path.join(DATA_DIR, 'devices.json')
const POLICY_FILE = path.join(DATA_DIR, 'policy.json')
const POLICY_STAMP_FILE = path.join(DATA_DIR, 'policy.approved.json')
const SHOT_DIR = process.env.NEKO_LINK_SHOT_DIR
  ? path.resolve(process.env.NEKO_LINK_SHOT_DIR)
  : path.join(os.tmpdir(), 'neko-link-shots')
const DISCOVERY_PORT = 48621
const VERSION = '1.1.4'
const ONLINE_TTL_MS = 4000
const CONFIG_LOCK = '__neko_link_config__'
const onlineCache = new Map()
const deviceLocks = new Map()

async function withDeviceLock(key, fn) {
  const prev = deviceLocks.get(key) || Promise.resolve()
  let release
  const gate = new Promise(r => { release = r })
  const tail = prev.then(() => gate)
  deviceLocks.set(key, tail)
  await prev
  try {
    return await fn()
  } finally {
    release()
    if (deviceLocks.get(key) === tail) deviceLocks.delete(key)
  }
}

function defaultPolicy() {
  return {
    version: 1,
    script: {
      baseBudgetMs: 12000,
      minBudgetMs: 15000,
      maxBudgetMs: 175000,
      clientGraceMs: 3000,
      endSettleMs: 250,
      endSettleActions: ['key', 'tap', 'click', 'longpress', 'launch'],
    },
    actions: {
      launch: { settleMs: 0 },
      type: { retryOn: ['NO_FOCUS_INPUT'], retryWindowMs: 800, retryIntervalMs: 120 },
    },
  }
}

function intInRange(value, fallback, min, max) {
  const n = Number(value)
  if (!Number.isFinite(n)) return fallback
  return Math.max(min, Math.min(max, Math.round(n)))
}

function normalizePolicy(raw) {
  const out = defaultPolicy()
  if (!raw || typeof raw !== 'object') return out
  const s = raw.script && typeof raw.script === 'object' ? raw.script : {}
  out.script.baseBudgetMs = intInRange(s.baseBudgetMs, out.script.baseBudgetMs, 0, 180000)
  out.script.minBudgetMs = intInRange(s.minBudgetMs, out.script.minBudgetMs, 1000, 180000)
  out.script.maxBudgetMs = intInRange(s.maxBudgetMs, out.script.maxBudgetMs, out.script.minBudgetMs, 180000)
  out.script.clientGraceMs = intInRange(s.clientGraceMs, out.script.clientGraceMs, 500, 10000)
  out.script.endSettleMs = intInRange(s.endSettleMs, out.script.endSettleMs, 0, 2000)
  if (Array.isArray(s.endSettleActions)) {
    out.script.endSettleActions = s.endSettleActions.filter(x => typeof x === 'string' && x.length > 0 && x.length < 40).slice(0, 20)
  }
  const a = raw.actions && typeof raw.actions === 'object' ? raw.actions : {}
  const launch = a.launch && typeof a.launch === 'object' ? a.launch : {}
  out.actions.launch.settleMs = intInRange(launch.settleMs, out.actions.launch.settleMs, 0, 3000)
  const type = a.type && typeof a.type === 'object' ? a.type : {}
  out.actions.type.retryWindowMs = intInRange(type.retryWindowMs, out.actions.type.retryWindowMs, 0, 5000)
  out.actions.type.retryIntervalMs = intInRange(type.retryIntervalMs, out.actions.type.retryIntervalMs, 50, 2000)
  if (Array.isArray(type.retryOn)) {
    out.actions.type.retryOn = type.retryOn.filter(x => typeof x === 'string' && /^[A-Z_]{2,40}$/.test(x)).slice(0, 5)
  }
  return out
}

/**
 * Hot policy is read from the local workspace on every script call. A policy
 * file only takes effect when its exact SHA-256 has been stamped by
 * scripts/hot-update.ps1 after that script verified a wired adb device.
 * Unapproved or invalid files never execute; built-in defaults are used.
 */
function loadPolicy() {
  const base = defaultPolicy()
  if (!fs.existsSync(POLICY_FILE)) return { policy: base, approved: false, reason: 'no-policy-file', sha256: null }
  let text
  let parsed
  try {
    text = fs.readFileSync(POLICY_FILE, 'utf8')
    parsed = JSON.parse(text)
  } catch {
    return { policy: base, approved: false, reason: 'invalid-policy', sha256: null }
  }
  const sha256 = crypto.createHash('sha256').update(text, 'utf8').digest('hex')
  let stamp = null
  try { stamp = JSON.parse(fs.readFileSync(POLICY_STAMP_FILE, 'utf8')) } catch {}
  const approved = !!(stamp && stamp.version === 1 && stamp.policySha256 === sha256 && typeof stamp.serial === 'string' && stamp.serial.length > 0)
  if (!approved) return { policy: base, approved: false, reason: 'not-approved', sha256 }
  const policy = normalizePolicy(parsed)
  return { policy, approved: true, reason: null, sha256 }
}

function loadConfig() {
  if (!fs.existsSync(DEVICES_FILE)) return { default: '', devices: {} }
  const cfg = JSON.parse(fs.readFileSync(DEVICES_FILE, 'utf8'))
  if (!cfg.devices || typeof cfg.devices !== 'object') cfg.devices = {}
  return cfg
}

function saveConfig(cfg) {
  fs.mkdirSync(DATA_DIR, { recursive: true })
  const tmp = `${DEVICES_FILE}.${process.pid}.${Date.now()}.${crypto.randomBytes(4).toString('hex')}.tmp`
  try {
    fs.writeFileSync(tmp, JSON.stringify(cfg, null, 2) + '\n', 'utf8')
    fs.renameSync(tmp, DEVICES_FILE)
  } catch (e) {
    try { fs.unlinkSync(tmp) } catch {}
    throw e
  }
}

/** Serialized read-modify-write; never overwrite a token that changed meanwhile. */
async function persistDeviceUpdate(key, patch, expectedToken) {
  await withDeviceLock(CONFIG_LOCK, async () => {
    const cfg = loadConfig()
    const cur = cfg.devices && cfg.devices[key]
    if (!cur) return
    if (expectedToken !== undefined && cur.token !== expectedToken) return
    Object.assign(cur, patch)
    saveConfig(cfg)
  })
}

function discoveryAuth(token, nonce, id) {
  return crypto.createHmac('sha256', String(token)).update(String(nonce) + '|' + String(id)).digest('hex')
}

/** Returns { nonce, replies }. Only nonce-bearing replies from this probe can be authenticated. */
function discover(timeoutMs = 950) {
  return new Promise(resolve => {
    let sock
    try {
      sock = dgram.createSocket({ type: 'udp4', reuseAddr: true })
    } catch {
      resolve([])
      return
    }
    const found = new Map()
    const nonce = crypto.randomBytes(16).toString('hex')
    let finished = false
    const finish = () => {
      if (finished) return
      finished = true
      try { sock.close() } catch {}
      resolve({ nonce, replies: [...found.values()] })
    }
    const timer = setTimeout(finish, timeoutMs)
    sock.on('error', () => { clearTimeout(timer); finish() })
    sock.on('message', (buf, rinfo) => {
      const s = buf.toString('utf8')
      if (!s.startsWith('NEKOLINK_REPLY ')) return
      try {
        const o = JSON.parse(s.slice('NEKOLINK_REPLY '.length))
        o.addr = rinfo.address
        found.set(o.id || rinfo.address, o)
      } catch {}
    })
    sock.bind(0, '0.0.0.0', () => {
      try { sock.setBroadcast(true) } catch {}
      const targets = new Set(['255.255.255.255'])
      try {
        const cfg = loadConfig()
        for (const d of Object.values(cfg.devices || {})) {
          if (d && typeof d.host === 'string' && /^\d+\.\d+\.\d+\.\d+$/.test(d.host)) {
            targets.add(d.host.split('.').slice(0, 3).join('.') + '.255')
          }
        }
      } catch {}
      const msg = Buffer.from('NEKOLINK_DISCOVER ' + VERSION + ' ' + nonce)
      const send = () => {
        for (const t of targets) {
          try { sock.send(msg, DISCOVERY_PORT, t) } catch {}
        }
      }
      send()
      setTimeout(send, 220)
    })
  })
}

async function api(dev, method, pathname, opts = {}) {
  const { body, timeout = 2500, allowFail = false } = opts
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), timeout)
  try {
    const headers = { 'X-Neko-Token': String(dev.token || '') }
    if (body !== undefined) headers['Content-Type'] = 'application/json'
    const res = await fetch(`http://${dev.host}:${dev.port || DISCOVERY_PORT}${pathname}`, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: ctl.signal,
    })
    const text = await res.text()
    let data
    try {
      data = JSON.parse(text)
    } catch {
      const err = new Error(`HTTP ${res.status}: ${text.slice(0, 180)}`)
      err.status = res.status
      throw err
    }
    if (!res.ok || data.ok === false) {
      const err = new Error(data.error || `HTTP ${res.status}`)
      err.status = res.status
      err.data = data
      if (allowFail) return data
      throw err
    }
    return data
  } catch (e) {
    if (e && e.name === 'AbortError') {
      const err = new Error('请求超时（' + timeout + 'ms）')
      err.code = 'CLIENT_TIMEOUT'
      throw err
    }
    throw e
  } finally {
    clearTimeout(timer)
  }
}

function pickDevice(cfg, nameArg) {
  const keys = Object.keys(cfg.devices || {})
  if (!keys.length) throw new Error('还没有配置手机：' + DEVICES_FILE)
  if (nameArg !== undefined && nameArg !== null && String(nameArg).trim() !== '') {
    const q = String(nameArg).trim().toLowerCase()
    const exact = keys.find(k => k.toLowerCase() === q)
    if (exact) return exact
    const m = keys.find(k => {
      const d = cfg.devices[k] || {}
      const vals = [k, d.label, d.model, d.device, d.id].filter(Boolean).map(v => String(v).toLowerCase())
      return vals.some(v => v === q || v.includes(q)) || q.includes(k.toLowerCase())
    })
    if (m) return m
    throw new Error('未知设备 "' + nameArg + '"，已配置：' + keys.join(', '))
  }
  if (cfg.default && cfg.devices[cfg.default]) return cfg.default
  if (keys.length === 1) return keys[0]
  throw new Error('配置了多台设备，请用 device 指定：' + keys.join(', '))
}

function matchDiscovered(dev, discovery) {
  if (!dev || !dev.id || !dev.token || !discovery || typeof discovery.nonce !== 'string') return null
  const replies = Array.isArray(discovery.replies) ? discovery.replies : []
  const expected = discoveryAuth(dev.token, discovery.nonce, dev.id)
  for (const f of replies) {
    if (!f || f.id !== dev.id || f.nonce !== discovery.nonce || typeof f.auth !== 'string') continue
    if (!/^[0-9a-fA-F]{64}$/.test(f.auth)) continue
    try {
      if (crypto.timingSafeEqual(Buffer.from(f.auth, 'hex'), Buffer.from(expected, 'hex'))) return f
    } catch {}
  }
  return null
}

async function resolveDevice(nameArg) {
  const cfg = loadConfig()
  const key = pickDevice(cfg, nameArg)
  const dev = cfg.devices[key]
  const cached = onlineCache.get(key)
  if (cached && cached.host === dev.host && cached.port === (dev.port || DISCOVERY_PORT) && cached.expiresAt > Date.now()) {
    return { key, dev, status: null, cfg, cached: true }
  }
  try {
    const status = await api(dev, 'GET', '/v1/status', { timeout: 1700 })
    onlineCache.set(key, { host: dev.host, port: dev.port || DISCOVERY_PORT, expiresAt: Date.now() + ONLINE_TTL_MS })
    return { key, dev, status, cfg }
  } catch (firstErr) {
    let found = { replies: [] }
    try { found = await discover(1000) } catch {}
    const m = matchDiscovered(dev, found)
    if (m) {
      const patch = { host: m.addr }
      if (m.port) patch.port = m.port
      await persistDeviceUpdate(key, patch, dev.token)
      Object.assign(dev, patch)
      try {
        const status = await api(dev, 'GET', '/v1/status', { timeout: 1900 })
        onlineCache.set(key, { host: dev.host, port: dev.port || DISCOVERY_PORT, expiresAt: Date.now() + ONLINE_TTL_MS })
        return { key, dev, status, cfg }
      } catch (e2) {
        throw new Error(`设备 ${key} 在 ${m.addr} 被发现但连不上：${e2.message}`)
      }
    }
    throw new Error(`连不上 ${key} (${dev.host || '?'}:${dev.port || DISCOVERY_PORT})：${firstErr.message}。请确认手机 NekoLink 服务在运行、和电脑在同一 Wi-Fi；IP 变了且发现失败时更新 ${DEVICES_FILE}（需配置 id 和 token 才能验证发现响应）`)
  }
}

function fmtRoot(st) {
  if (st.root && st.root.granted) return 'Root已授权'
  if (st.root && st.root.checked) return 'Root未授权(仅无障碍)'
  return 'Root检查中'
}

function fmtStatus(key, dev, st) {
  const a = st.accessibility && st.accessibility.connected ? '无障碍可用' : '无障碍未连接'
  const c = st.capabilities || {}
  const caps = `树${c.accessibility ? '✓' : '✗'} 手势${c.gestures ? '✓' : '✗'} 输入${c.ime ? '✓' : '✗'} 截图${c.screenshot ? '✓' : '✗'} 后台启动${c.backgroundStart ? '✓' : '✗'} Root${c.root ? '✓' : '✗'}`
  const state = st.screenOn === false ? ' | 屏幕灭' : (st.locked ? ' | 已锁屏' : ' | 屏幕亮')
  const ver = st.version ? ' | v' + st.version : ''
  const fg = st.foreground && st.foreground.package
    ? ` | 前台 ${st.foreground.package}${st.foreground.title ? ' "' + st.foreground.title + '"' : ''}`
    : ''
  const bat = st.battery && typeof st.battery.level === 'number'
    ? ` | 电量 ${st.battery.level}%${st.battery.charging ? ' 充电中' : ''}`
    : ''
  const launchNote = c.backgroundStart === false ? ' | 后台启动权限未开（小米/红米需允许「后台弹出界面」）' : ''
  const awake = st.awake && st.awake.held ? ` | 保持亮屏中(剩余约${Math.ceil((st.awake.remainingMs || 0) / 1000)}s)` : (st.awake && st.awake.auto === false ? ' | 自动保持亮屏关' : '')
  return `[在线] ${key}${dev.label ? ' (' + dev.label + ')' : ''} | ${st.manufacturer || ''} ${st.model || ''} | ${dev.host}:${dev.port || DISCOVERY_PORT} | Android ${st.android || '?'} (SDK ${st.sdk || '?'})${ver} | ${a} | ${fmtRoot(st)} | 能力:${caps}${state} | ${st.screen ? st.screen.width + 'x' + st.screen.height : '?'}${fg}${bat}${launchNote}${awake}`
}

async function toolStatus(args) {
  const cfg = loadConfig()
  const keys = args && args.device ? [pickDevice(cfg, args.device)] : Object.keys(cfg.devices || {})
  if (!keys.length) {
    return { ok: false, text: '还没有配置手机。请先安装 NekoLink APK 并把 token 写入 ' + DEVICES_FILE }
  }
  const rows = []
  const offline = []
  for (const key of keys) {
    const dev = cfg.devices[key]
    try {
      const st = await api(dev, 'GET', '/v1/status', { timeout: 1500 })
      rows.push({ key, ok: true, text: fmtStatus(key, dev, st) })
    } catch (e) {
      offline.push({ key, err: e.message })
    }
  }
  let found = { replies: [] }
  if (offline.length) {
    try { found = await discover(950) } catch {}
    for (const off of offline) {
      const dev = cfg.devices[off.key]
      const m = matchDiscovered(dev, found)
      if (!m) {
        rows.push({ key: off.key, ok: false, text: `[离线] ${off.key} (${dev.host || '?'}:${dev.port || DISCOVERY_PORT}) — ${off.err}` })
        continue
      }
      const patch = { host: m.addr }
      if (m.port) patch.port = m.port
      await persistDeviceUpdate(off.key, patch, dev.token)
      Object.assign(dev, patch)
      try {
        const st = await api(dev, 'GET', '/v1/status', { timeout: 1800 })
        rows.push({ key: off.key, ok: true, text: fmtStatus(off.key, dev, st) })
      } catch (e) {
        rows.push({ key: off.key, ok: false, text: `[离线] ${off.key} (${m.addr}) — ${e.message}` })
      }
    }
  }
  const pmeta = loadPolicy()
  const policyLabel = pmeta.approved ? '热策略已批准' : '热策略未批准/使用默认'
  const lines = [`NekoLink 插件 v${VERSION} 已配置 ${keys.length} 台${cfg.default ? '，默认 ' + cfg.default : ''}（${policyLabel}）：`]
  for (const r of rows) lines.push('- ' + r.text)
  if (found.replies.length) {
    const known = new Set(Object.values(cfg.devices).map(d => d.id).filter(Boolean))
    for (const f of found.replies) {
      if (!known.has(f.id)) lines.push(`- [发现未配置设备] ${f.model || '?'} @ ${f.addr} id=${f.id}（需要把它的 token 写入 ${DEVICES_FILE} 才能控制）`)
    }
  }
  const anyOk = rows.some(r => r.ok)
  return { ok: anyOk, text: lines.join('\n') }
}

function fmtTree(key, dev, t) {
  const head = `[${key}] pkg=${t.pkg || '(none)'}${t.title ? ' title="' + t.title + '"' : ''} | screen=${t.width}x${t.height} | nodes=${(t.nodes || []).length}${t.truncated ? ' | 已截断，可提高 max' : ''}`
  const lines = [head]
  for (const n of t.nodes || []) {
    let line = '#' + n.i + ' '
    if (n.class) line += '{' + n.class + '} '
    if (n.text) line += '"' + String(n.text).replace(/"/g, '\\"') + '"'
    if (n.desc && n.desc !== n.text) {
      if (n.text) line += ' '
      line += 'd="' + String(n.desc).replace(/"/g, '\\"') + '"'
    }
    if (n.rid) line += ' #' + n.rid
    const b = Array.isArray(n.b) && n.b.length === 4 ? n.b : null
    const interactive = n.clickable || n.longClickable || n.editable || n.scrollable || n.checkable
    if (interactive && b) line += ` @(${Math.round((b[0] + b[2]) / 2)},${Math.round((b[1] + b[3]) / 2)})`
    let flags = ''
    if (n.clickable) flags += 'c'
    if (n.longClickable) flags += 'l'
    if (n.editable) flags += 'e'
    if (n.scrollable) flags += 's'
    if (n.checkable) flags += 'k'
    if (n.checked) flags += '✓'
    if (n.selected) flags += '*'
    if (n.focused) flags += 'f'
    if (n.disabled) flags += '!'
    if (flags) line += ' [' + flags + ']'
    lines.push(line)
  }
  if (lines.length === 1) lines.push('(没有可读控件；可能页面在 WebView 或无障碍未连接)')
  return lines.join('\n')
}

async function toolTree(args) {
  const { key, dev } = await resolveDevice(args && args.device)
  let max = 60
  if (args && args.max !== undefined) {
    const n = Number(args.max)
    if (!Number.isFinite(n)) throw new Error('max 必须是数字')
    max = Math.max(1, Math.min(200, Math.round(n)))
  }
  const qs = new URLSearchParams({ max: String(max) })
  if (args && args.onlyClickable === true) qs.set('onlyClickable', '1')
  if (args && args.onlyEditable === true) qs.set('onlyEditable', '1')
  if (args && typeof args.contains === 'string' && args.contains !== '') qs.set('contains', args.contains)
  const t = await api(dev, 'GET', '/v1/tree?' + qs.toString(), { timeout: 8000 })
  return { ok: true, text: fmtTree(key, dev, t) }
}

const ACTION_FIELDS = ['index', 'text', 'x', 'y', 'x1', 'y1', 'x2', 'y2', 'durationMs', 'direction', 'key', 'package', 'cmd', 'ms', 'rid', 'notPackage', 'timeoutMs', 'intervalMs', 'disappear', 'clipboardFallback', 'observe', 'enabled']
const ACT_ALLOWED = ['tap', 'longpress', 'swipe', 'scroll', 'type', 'key', 'launch', 'shell', 'wait', 'wait_for', 'keep_awake', 'root_check']

function errText(key, action, data) {
  const code = data.error || 'UNKNOWN_ERROR'
  let msg = `[${key}] ${action} 失败：${code}${data.message ? ' — ' + data.message : ''}`
  if (data.detail && !data.message) msg += '（' + data.detail + '）'
  if (action === 'shell') {
    let out = String(data.output || '').trim()
    if (out.length > 2000) out = out.slice(0, 2000) + '\n…(输出已截断)'
    msg += ` exit=${data.exit} usedRoot=${data.usedRoot}` + (out ? '\n' + out : '')
  }
  if (data.elapsedMs !== undefined) msg += `（等待 ${data.elapsedMs}ms，${data.attempts || '?'} 次）`
  return msg
}

function obsText(ob) {
  if (!ob || typeof ob !== 'object') return ''
  let s = ''
  if (ob.foreground && ob.foreground.package) s += ` | 前台 ${ob.foreground.package}${ob.foreground.title ? ' "' + ob.foreground.title + '"' : ''}`
  if (ob.packageChanged === true) s += ' | 前台已变化'
  if (ob.sameTree === true) s += ' | 树未变'
  else {
    const clean = arr => (arr || []).slice(0, 5).map(x => String(x).split('|').pop())
    const ap = clean(ob.appeared)
    const dis = clean(ob.disappeared)
    if (ap.length) s += ` | 新增[${ap.join('、')}]`
    if (dis.length) s += ` | 消失[${dis.join('、')}]`
    if (!ap.length && !dis.length) s += ` | 树未变`
  }
  return s
}

async function toolAct(args) {
  const a = args && typeof args === 'object' ? args : {}
  const action = a.action
  if (!ACT_ALLOWED.includes(action)) throw new Error('action 必须是 ' + ACT_ALLOWED.join('/') + ' 之一')
  const key0 = pickDevice(loadConfig(), a.device)
  return await withDeviceLock(key0, async () => {
    const { key, dev } = await resolveDevice(a.device)
    const payload = { action }
    for (const k of ACTION_FIELDS) {
      if (a[k] !== undefined && a[k] !== null) payload[k] = a[k]
    }
    if (action === 'type') {
      if (typeof payload.text !== 'string') throw new Error('type 需要 text')
      payload.replace = a.replace !== false
      payload.enter = a.enter === true
      payload.clipboardFallback = a.clipboardFallback === true
    }
    let timeout = 9000
    if (action === 'shell') timeout = 23000
    else if (action === 'wait') timeout = 12000
    else if (action === 'root_check') timeout = 22000
    else if (action === 'wait_for') timeout = Math.min((Number(payload.timeoutMs) || 5000) + 5000, 40000)
    payload.deadlineMs = Math.max(1000, timeout - 1000)
    const data = await api(dev, 'POST', '/v1/act', { body: payload, timeout, allowFail: true })
    if (action === 'root_check') {
      return { ok: data.granted === true, text: `[${key}] Root ${data.granted ? '已授权' : '未授权（继续使用无障碍模式）'}` }
    }
    if (!data.ok) return { ok: false, text: errText(key, action, data) }
    const obs = obsText(data.observation)
    if (action === 'tap' || action === 'longpress') {
      const t = data.target
      const what = t ? `#${t.index} "${t.text || t.desc || ''}"` : `(${data.x},${data.y})`
      return { ok: true, text: `[${key}] 已${action === 'longpress' ? '长按' : '点按'} ${what} @(${data.x},${data.y})${obs}` }
    }
    if (action === 'swipe') {
      const via = data.via === 'scroll_action' ? '（手势未完成，已用控件滚动兜底）' : ''
      return { ok: true, text: `[${key}] 已滑动 (${a.x1},${a.y1}) → (${a.x2},${a.y2})${via}${obs}` }
    }
    if (action === 'scroll') return { ok: true, text: `[${key}] 已滚动（${a.direction || 'down'}）${obs}` }
    if (action === 'type') {
      const m = /^OK:(\d+)(?::(\w+))?(?::(enter_\w+))?/.exec(String(data.detail || ''))
      const len = m ? m[1] : '?'
      const method = m && m[2] === 'paste' ? '（剪贴板回退）' : ''
      const enterNote = !a.enter ? '' : (data.enterTriggered === false ? '，但输入法未确认回车' : '，已触发输入法回车')
      return { ok: true, text: `[${key}] 已向输入框写入文字${method}，${a.replace === false ? '追加' : '覆盖'}后长度 ${len}${enterNote}${obs}` }
    }
    if (action === 'key') return { ok: true, text: `[${key}] 已发送按键 ${a.key}${obs}` }
    if (action === 'launch') return { ok: true, text: `[${key}] 已启动 ${a.package}${data.via === 'root' ? '（root）' : ''}${obs}` }
    if (action === 'shell') {
      let out = String(data.output || '').trim()
      if (out.length > 14000) out = out.slice(0, 14000) + '\n…(输出已截断)'
      const fallback = data.fellBackFromRoot ? '（Root 已失效，已回退到应用身份执行）' : ''
      return { ok: true, text: `[${key}] shell exit=${data.exit} usedRoot=${data.usedRoot}${fallback}\n$ ${a.cmd}${out ? '\n' + out : '\n(无输出)'}` }
    }
    if (action === 'wait') return { ok: true, text: `[${key}] 已等待 ${data.ms !== undefined ? data.ms : Math.max(0, Math.min(Number(a.ms) || 300, 10000))}ms${obs}` }
    if (action === 'wait_for') {
      return { ok: true, text: `[${key}] wait_for 条件已满足（${data.elapsedMs}ms，${data.attempts} 次检查）${obs}` }
    }
    if (action === 'keep_awake') {
      const on = data.awake === true || data.held === true
      const detail = on ? `剩余约 ${Math.ceil((data.remainingMs || 0) / 1000)}s` : '已释放屏幕唤醒锁'
      return { ok: true, text: `[${key}] 保持亮屏${on ? '已开启' : '已关闭'}（${detail}）` }
    }
    return { ok: true, text: `[${key}] ${action} 完成${obs}` }
  })
}

async function toolShot(args) {
  const a = args && typeof args === 'object' ? args : {}
  const fmtArg = String(a.format || 'png').toLowerCase()
  if (!['png', 'jpeg', 'jpg'].includes(fmtArg)) throw new Error('format 只支持 png 或 jpeg')
  const jpeg = fmtArg === 'jpeg' || fmtArg === 'jpg'
  const qs = new URLSearchParams()
  qs.set('format', jpeg ? 'jpeg' : 'png')
  if (jpeg) qs.set('quality', String(Math.max(1, Math.min(100, Math.round(Number(a.quality) || 80)))))
  if (typeof a.crop === 'string' && a.crop.trim() !== '') qs.set('crop', a.crop.trim())
  const { key, dev } = await resolveDevice(a.device)
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), 15000)
  let res
  try {
    res = await fetch(`http://${dev.host}:${dev.port || DISCOVERY_PORT}/v1/screenshot?${qs.toString()}`, {
      headers: { 'X-Neko-Token': String(dev.token || '') },
      signal: ctl.signal,
    })
    if (!res.ok) {
      const txt = await res.text()
      let msg = 'HTTP ' + res.status
      try {
        const j = JSON.parse(txt)
        msg = (j.error || msg) + (j.message ? ' — ' + j.message : '')
      } catch {}
      throw new Error(msg)
    }
    const sw = res.headers.get('x-screen-width') || '?'
    const sh = res.headers.get('x-screen-height') || '?'
    const iw = res.headers.get('x-image-width') || '?'
    const ih = res.headers.get('x-image-height') || '?'
    const ox = res.headers.get('x-offset-x') || '0'
    const oy = res.headers.get('x-offset-y') || '0'
    const scale = res.headers.get('x-scale') || '1.0'
    const buf = Buffer.from(await res.arrayBuffer())
    fs.mkdirSync(SHOT_DIR, { recursive: true })
    const d = new Date()
    const p2 = n => String(n).padStart(2, '0')
    const stamp = `${d.getFullYear()}${p2(d.getMonth() + 1)}${p2(d.getDate())}-${p2(d.getHours())}${p2(d.getMinutes())}${p2(d.getSeconds())}`
    const suffix = String(a.name || '').replace(/[^a-zA-Z0-9._-]/g, '_').slice(0, 40)
    const ext = jpeg ? 'jpg' : 'png'
    const file = path.join(SHOT_DIR, `${key}-${stamp}${suffix ? '-' + suffix : ''}.${ext}`)
    fs.writeFileSync(file, buf)
    return { ok: true, text: `[${key}] 截图已保存：${file}（${ext}${jpeg ? ' q=' + qs.get('quality') : ''}，${Math.round(buf.length / 1024)} KB）\n屏幕 ${sw}x${sh}，图片 ${iw}x${ih}，裁剪偏移 (${ox},${oy})，缩放比 ${scale}` }
  } catch (e) {
    if (e && e.name === 'AbortError') return { ok: false, text: `[${key}] 截图超时` }
    return { ok: false, text: `[${key}] 截图失败：${e.message}` }
  } finally {
    clearTimeout(timer)
  }
}

async function toolApps(args) {
  const a = args && typeof args === 'object' ? args : {}
  const { key, dev } = await resolveDevice(a.device)
  const qs = new URLSearchParams()
  if (typeof a.query === 'string') qs.set('q', a.query)
  const limit = a.limit !== undefined ? Math.max(1, Math.min(100, Math.round(Number(a.limit) || 20))) : 20
  qs.set('limit', String(limit))
  const data = await api(dev, 'GET', '/v1/apps?' + qs.toString(), { timeout: 7000 })
  const apps = data.apps || []
  if (!apps.length) return { ok: false, text: `[${key}] 没找到匹配的应用（query="${a.query || ''}"）` }
  const lines = [`[${key}] 应用查询 "${a.query || ''}"：共 ${data.total} 个，显示 ${apps.length} 个`]
  for (const app of apps) lines.push(`- ${app.label || '(无名称)'} — ${app.package}`)
  return { ok: true, text: lines.join('\n') }
}

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, Math.max(0, ms)))
}

function buildScriptStep(raw) {
  if (!raw || typeof raw !== 'object') throw new Error('每个 step 必须是对象')
  if (!ACT_ALLOWED.includes(raw.action)) throw new Error('不支持的 step action: ' + raw.action)
  const st = { action: raw.action }
  for (const k of ACTION_FIELDS) {
    if (raw[k] !== undefined && raw[k] !== null) st[k] = raw[k]
  }
  if (raw.action === 'type') {
    st.replace = raw.replace !== false
    st.enter = raw.enter === true
    st.clipboardFallback = raw.clipboardFallback === true
  }
  delete st.observe
  return st
}

function estimateStepMs(st) {
  const n = (v, d) => Number.isFinite(Number(v)) ? Number(v) : d
  switch (st.action) {
    case 'shell': return 22000
    case 'root_check': return 22000
    case 'wait': return Math.max(0, Math.min(n(st.ms, 300), 10000))
    case 'wait_for': return Math.max(100, Math.min(n(st.timeoutMs, 5000), 30000)) + 1000
    case 'swipe': return Math.max(60, Math.min(n(st.durationMs, 320), 5000)) + 2500
    case 'tap': case 'click': case 'longpress': return Math.max(30, Math.min(n(st.durationMs, st.action === 'longpress' ? 700 : 60), 3000)) + 1000
    case 'type': return 3000
    case 'launch': return 4000
    default: return 1000
  }
}

function copyStepResult(sum, r) {
  for (const k of ['error', 'message', 'detail', 'gesture', 'via', 'elapsedMs', 'attempts', 'matched',
    'x', 'y', 'key', 'usedRoot', 'fellBackFromRoot', 'exit', 'method', 'package', 'enterTriggered', 'warning']) {
    if (r[k] !== undefined) sum[k] = r[k]
  }
  if (r.target !== undefined) sum.target = r.target
  if (r.output !== undefined) {
    const out = String(r.output)
    sum.output = out.length > 1200 ? out.slice(0, 1200) + '…' : out
  }
}

function statusToCurrent(st) {
  if (!st || typeof st !== 'object') return {}
  return {
    foreground: st.foreground,
    screen: st.screen,
    screenOn: st.screenOn,
    locked: st.locked,
    accessibility: !!(st.accessibility && st.accessibility.connected),
    root: !!(st.root && st.root.granted),
  }
}

async function callStep(dev, payload, stepDeadlineAt, policy) {
  const grace = policy.script.clientGraceMs
  const action = payload.action
  const typePolicy = policy.actions.type
  const retryable = action === 'type' && typePolicy.retryWindowMs > 0
  const retryUntil = retryable ? Date.now() + Math.min(typePolicy.retryWindowMs, Math.max(0, stepDeadlineAt - Date.now())) : 0
  let attempts = 0
  while (true) {
    attempts++
    const remaining = Math.max(1, stepDeadlineAt - Date.now())
    const deadlineMs = Math.max(1000, Math.min(180000, Math.floor(remaining)))
    payload.deadlineMs = deadlineMs
    let data
    try {
      data = await api(dev, 'POST', '/v1/act', { body: payload, timeout: deadlineMs + grace, allowFail: true })
    } catch (e) {
      if (e && e.code === 'CLIENT_TIMEOUT') {
        return { ok: false, error: 'CLIENT_TIMEOUT', message: `动作 ${action} 客户端超时，结果未知；请先用 phone_status 确认当前状态` }
      }
      throw e
    }
    const canRetry = retryable && data && data.ok === false && typePolicy.retryOn.includes(data.error)
      && Date.now() < retryUntil && Date.now() < stepDeadlineAt
    if (!canRetry) {
      if (attempts > 1) data.hotRetries = attempts - 1
      return data
    }
    const waitMs = Math.max(0, Math.min(typePolicy.retryIntervalMs, retryUntil - Date.now(), stepDeadlineAt - Date.now()))
    await sleep(waitMs)
  }
}

async function toolScript(args) {
  const a = args && typeof args === 'object' ? args : {}
  if (!Array.isArray(a.steps) || a.steps.length < 1) throw new Error('steps 必须是非空数组')
  if (a.steps.length > 50) throw new Error('steps 最多 50 步')
  const key0 = pickDevice(loadConfig(), a.device)
  return await withDeviceLock(key0, async () => {
    const { key, dev } = await resolveDevice(a.device)
    const steps = a.steps.map(buildScriptStep)
    const meta = loadPolicy()
    const policy = meta.policy
    let est = policy.script.baseBudgetMs
    for (const st of steps) est += estimateStepMs(st)
    const budget = Math.max(policy.script.minBudgetMs, Math.min(est, policy.script.maxBudgetMs))
    const start = Date.now()
    const deadlineAt = start + budget
    const data = { action: 'script', ok: false, executed: 0, total: steps.length, steps: [] }
    let failedAt = -1
    for (let i = 0; i < steps.length; i++) {
      const st = steps[i]
      const sum = { i, action: st.action, ok: false }
      if (st.action === 'script') {
        sum.error = 'INVALID_PARAM'
        sum.message = 'script 不能嵌套 script'
        data.steps.push(sum)
        failedAt = i
        break
      }
      if (Date.now() >= deadlineAt) {
        sum.error = 'TIMEOUT'
        sum.message = '整批截止时间已到，后续步骤未执行'
        data.steps.push(sum)
        failedAt = i
        break
      }
      // Each hot step is still a single token-protected primitive call on the
      // phone; orchestration, retries and waits live here in the host plugin.
      const stepBudget = Math.max(0, deadlineAt - Date.now())
      const r = await callStep(dev, st, Date.now() + stepBudget, policy)
      sum.ok = r.ok === true
      copyStepResult(sum, r)
      data.steps.push(sum)
      data.executed = i + 1
      if (!sum.ok) {
        failedAt = i
        break
      }
      const settleMs = st.action === 'launch' ? policy.actions.launch.settleMs : 0
      if (settleMs > 0 && Date.now() < deadlineAt) await sleep(Math.min(settleMs, deadlineAt - Date.now()))
    }
    data.ok = failedAt < 0 && data.executed === steps.length
    if (failedAt >= 0) data.failedAt = failedAt
    if (data.ok && policy.script.endSettleMs > 0 && steps.length > 0) {
      const lastAct = steps[steps.length - 1].action
      if (policy.script.endSettleActions.includes(lastAct) && Date.now() < deadlineAt) {
        await sleep(Math.min(policy.script.endSettleMs, deadlineAt - Date.now()))
      }
    }
    try {
      const st = await api(dev, 'GET', '/v1/status', { timeout: 2500 })
      data.current = statusToCurrent(st)
    } catch {
      data.current = {}
    }
    const timeout = budget
    if (!data.ok && data.steps.some(s => s.error === 'CLIENT_TIMEOUT')) {
      return { ok: false, text: `[${key}] script 结果未知：某一步在 ${timeout}ms 整批预算内未收到响应，请先用 phone_status 确认当前状态` }
    }
    let head = `[${key}] script ${data.ok ? '成功' : '失败'} ${data.executed}/${data.total}`
    if (!data.ok && data.failedAt !== undefined) head += `，卡在第 ${data.failedAt + 1} 步`
    if (!meta.approved) head += `（策略使用内置默认：${meta.reason}）`
    const lines = [head]
    for (const st of data.steps || []) {
      let d = ''
      if (st.action === 'tap' || st.action === 'longpress' || st.action === 'click') {
        d = st.target ? `#${st.target.index} "${st.target.text || st.target.desc || ''}"` : (st.x !== undefined ? `(${st.x},${st.y})` : '')
      } else if (st.action === 'swipe') {
        d = st.via === 'scroll_action' ? '已用控件滚动兜底' : ''
      } else if (st.action === 'scroll') d = ''
      else if (st.action === 'type') {
        const m = /^OK:(\d+)(?::(\w+))?(?::(enter_\w+))?/.exec(String(st.detail || ''))
        d = m ? `长度 ${m[1]}${m[2] === 'paste' ? '（剪贴板回退）' : ''}${m[3] === 'enter_failed' ? '（输入法未确认回车）' : ''}` : ''
      } else if (st.action === 'key') d = String(st.key || '')
      else if (st.action === 'launch') d = String(st.package || '')
      else if (st.action === 'shell') d = `exit=${st.exit}${st.fellBackFromRoot ? '（Root 失效，已回退应用身份）' : ''}`
      else if (st.action === 'wait_for') d = `${st.elapsedMs}ms / ${st.attempts} 次`
      if (!st.ok) {
        d += (st.error ? ' ' + st.error : '') + (st.message ? ' — ' + st.message : '')
        if (st.action === 'shell' && st.output) {
          let out = String(st.output).trim()
          if (out.length > 500) out = out.slice(0, 500) + '…'
          d += '\n     ' + out.replace(/\n/g, '\n     ')
        }
      }
      lines.push(`  ${st.i + 1}. ${st.ok ? '✓' : '✗'} ${st.action}${d ? ' ' + d : ''}`)
    }
    const cur = data.current || {}
    if (cur.foreground && cur.foreground.package) {
      lines.push(`当前前台：${cur.foreground.package}${cur.foreground.title ? ' "' + cur.foreground.title + '"' : ''}${cur.screen ? ' | ' + cur.screen.width + 'x' + cur.screen.height : ''}${cur.locked ? ' | 已锁屏' : ''}`)
    } else if (cur.screen) {
      lines.push(`当前：无障碍${cur.accessibility ? '可用' : '断开'} | Root${cur.root ? '已授权' : '未授权'} | ${cur.screen.width}x${cur.screen.height}${cur.locked ? ' | 已锁屏' : ''}`)
    }
    return { ok: data.ok === true, text: lines.join('\n') }
  })
}

const outSchema = {
  type: 'object',
  properties: {
    ok: { type: 'boolean' },
    text: { type: 'string' },
  },
  required: ['ok', 'text'],
}

function render(_args, value) {
  const v = value && typeof value === 'object' ? value : {}
  return [{ type: 'text', text: String(v.text || (v.ok ? '完成' : '失败')) }]
}

const deviceParam = {
  type: 'string',
  description: '可选，设备名（如 note12、k90）；不填用默认设备。',
}

export function apply(ctx) {
  const stepProps = {
    action: { type: 'string', enum: ACT_ALLOWED, description: '动作。' },
    index: { type: 'integer', minimum: 0, description: 'tap/longpress 目标编号（来自 phone_tree），或 scroll 的可滚动控件编号。' },
    text: { type: 'string', description: 'tap/longpress 按控件文字匹配；type 要输入的文字；wait_for 要等待出现的文本（包含匹配，忽略大小写）。' },
    x: { type: 'number', description: 'tap/longpress 的屏幕 X，或 swipe 起点 X，或 scroll 参考点 X。' },
    y: { type: 'number', description: 'tap/longpress 的屏幕 Y，或 swipe 起点 Y，或 scroll 参考点 Y。' },
    x1: { type: 'number', description: 'swipe 起点 X。' },
    y1: { type: 'number', description: 'swipe 起点 Y。' },
    x2: { type: 'number', description: 'swipe 终点 X。' },
    y2: { type: 'number', description: 'swipe 终点 Y。' },
    durationMs: { type: 'integer', minimum: 30, maximum: 5000, description: '手势持续毫秒，长按默认 700，滑动默认 320。' },
    direction: { type: 'string', enum: ['down', 'up', 'forward', 'backward'], description: 'scroll 方向：down/forward 看下面内容，up/backward 看上面内容。' },
    key: { type: 'string', description: '按键名：back/home/recents/notifications/quick_settings/enter/delete 无需 Root；power/sleep/wakeup/volume_up/volume_down/up/down/left/right/tab/menu/escape/search 需 Root。' },
    package: { type: 'string', description: 'launch 包名；wait_for 时表示等前台切到该包名。' },
    cmd: { type: 'string', description: 'shell 命令。' },
    replace: { type: 'boolean', description: 'type 是否覆盖原文本，默认 true；false 为追加。' },
    enter: { type: 'boolean', description: 'type 后是否触发输入法回车，默认 false。' },
    ms: { type: 'integer', minimum: 0, maximum: 10000, description: 'wait 等待毫秒。' },
    rid: { type: 'string', description: 'wait_for 等待的资源 id（包含匹配，如 input、icon_title）。' },
    notPackage: { type: 'string', description: 'wait_for 等待前台离开该包名。' },
    timeoutMs: { type: 'integer', minimum: 100, maximum: 1800000, description: 'wait_for 超时毫秒（默认 5000，超过 30000 按 30000 算）；keep_awake 保持毫秒（默认 120000，范围 1000-1800000）。' },
    intervalMs: { type: 'integer', minimum: 80, maximum: 5000, description: 'wait_for 轮询间隔毫秒，默认 250。' },
    disappear: { type: 'boolean', description: 'wait_for 改为等待文本/资源 id 消失或前台离开指定包名，默认 false。' },
    clipboardFallback: { type: 'boolean', description: 'type 时 SET_TEXT 被拒是否尝试剪贴板粘贴回退，默认 false。' },
    enabled: { type: 'boolean', description: 'keep_awake 时 true 开启保持亮屏，false 立即释放唤醒锁。' },
  }
  const tools = [
    {
      name: 'phone_status',
      description: '查看已配置手机：在线、版本、能力位（无障碍/手势/输入/截图/后台启动/保持亮屏/Root）、屏幕亮/锁屏、前台应用、分辨率、电量、地址、当前是否正保持亮屏。不填 device 检查全部。',
      parameters: { type: 'object', properties: { device: deviceParam }, additionalProperties: false },
      output: { schema: outSchema, render },
      async execute(args) { return await toolStatus(args || {}) },
    },
    {
      name: 'phone_tree',
      description: '读取当前窗口精简控件树：每行 #编号 类型 "文字" 描述 #资源id @(中心坐标) [c可点 l长按 e输入 s滚动 k可勾选 f焦点 !禁用]。支持 onlyClickable / onlyEditable / contains 过滤省 token；操作前先看它。',
      parameters: {
        type: 'object',
        properties: {
          device: deviceParam,
          max: { type: 'integer', minimum: 1, maximum: 200, description: '最多返回节点数（过滤后计入），默认 60。' },
          onlyClickable: { type: 'boolean', description: '只返回可点击/可长按/可勾选控件。' },
          onlyEditable: { type: 'boolean', description: '只返回可编辑输入框。' },
          contains: { type: 'string', description: '只返回文字/描述/资源 id/类名包含该子串的节点，忽略大小写。' },
        },
        additionalProperties: false,
      },
      output: { schema: outSchema, render },
      async execute(args) { return await toolTree(args || {}) },
    },
    {
      name: 'phone_act',
      description: '操作手机。tap/longpress（index 或 text 或 x,y）；swipe（x1,y1,x2,y2）；scroll（direction=down/up）；type（中文安全写焦点输入框，可 replace/enter/clipboardFallback）；key（back/home/recents/notifications/quick_settings/enter/delete 免 Root，其余见 status.capabilities.keys）；launch（package，无 Root 需悬浮窗权限）；shell（cmd）；wait（ms）；wait_for（text/rid 出现，disappear=true 等消失，package 等前台切到，notPackage 等离开，timeoutMs/intervalMs）；keep_awake（enabled 默认 true，timeoutMs 默认 120000 最长 1800000；false 立即释放）；root_check。每次操控请求都会自动把亮屏保持 60 秒。observe=true 返回动作后前台与控件树变化摘要。失败返回规范错误码与说明。点击、发消息、装软件等副作用操作先看清对象并得到主人同意。',
      parameters: {
        type: 'object',
        properties: { device: deviceParam, ...stepProps, observe: { type: 'boolean', description: '动作后约 180ms 返回前台与控件树变化摘要。' } },
        required: ['action'],
        additionalProperties: false,
      },
      output: { schema: outSchema, render },
      async execute(args) { return await toolAct(args) },
    },
    {
      name: 'phone_shot',
      description: '按需截图并保存为工作区文件，返回路径、真实屏幕尺寸、图片尺寸、裁剪偏移、缩放比。默认 PNG，可 format=jpeg + quality 省空间，crop="x,y,w,h" 只截区域。平时优先 phone_tree。',
      parameters: {
        type: 'object',
        properties: {
          device: deviceParam,
          name: { type: 'string', description: '文件名后缀（仅字母数字._-）。' },
          format: { type: 'string', enum: ['png', 'jpeg'], description: '格式，默认 png。' },
          quality: { type: 'integer', minimum: 1, maximum: 100, description: 'JPEG 质量 1-100，默认 80。' },
          crop: { type: 'string', description: '裁剪区域 "x,y,width,height"（截图像素）。' },
        },
        additionalProperties: false,
      },
      output: { schema: outSchema, render },
      async execute(args) { return await toolShot(args || {}) },
    },
    {
      name: 'phone_apps',
      description: '按名称或包名模糊查询可启动应用，返回名称与包名，避免 launch 猜包名。',
      parameters: {
        type: 'object',
        properties: {
          device: deviceParam,
          query: { type: 'string', description: '名称或包名关键字，忽略大小写；不填列出前 limit 个。' },
          limit: { type: 'integer', minimum: 1, maximum: 100, description: '最多返回个数，默认 20。' },
        },
        additionalProperties: false,
      },
      output: { schema: outSchema, render },
      async execute(args) { return await toolApps(args || {}) },
    },
    {
      name: 'phone_script',
      description: '一次提交动作数组按顺序执行（tap/swipe/scroll/type/key/launch/wait/wait_for），由 DSH 插件逐步调用手机单步原语编排（热策略控制等待/重试/整批预算），任一步失败立即停止，返回已执行步骤、失败步骤和当前前台状态。省多轮往返；同设备串行加锁。步骤参数同 phone_act（不含 device/observe）。',
      parameters: {
        type: 'object',
        properties: {
          device: deviceParam,
          steps: {
            type: 'array', minItems: 1, maxItems: 50,
            description: '按顺序执行的动作列表；任一步失败即停止。',
            items: { type: 'object', properties: stepProps, required: ['action'], additionalProperties: false },
          },
        },
        required: ['steps'],
        additionalProperties: false,
      },
      output: { schema: outSchema, render },
      async execute(args) { return await toolScript(args || {}) },
    },
  ]
  const disposers = tools.map(tool => ctx.tools.register(tool))
  return () => {
    for (const d of disposers) {
      try {
        if (typeof d === 'function') d()
        else if (d && typeof d.dispose === 'function') d.dispose()
      } catch {}
    }
  }
}
