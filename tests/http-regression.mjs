// NekoLink v1.0.4 / plugin v1.1.2 regression checks.
// Usage: node tests/http-regression.mjs [deviceName]
// Reads data/devices.json directly; NEVER prints token values.
import fs from 'node:fs'
import path from 'node:path'
import net from 'node:net'
import dgram from 'node:dgram'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const cfg = JSON.parse(fs.readFileSync(path.join(root, 'data', 'devices.json'), 'utf8'))
const key = process.argv[2] || cfg.default || Object.keys(cfg.devices)[0]
const dev = cfg.devices[key]
if (!dev || !dev.host || !dev.token) throw new Error('device config needs host and token')
const port = dev.port || 48621
const base = `http://${dev.host}:${port}`
const results = []

function check(name, cond, detail = '') {
  results.push({ name, ok: !!cond })
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${name}${detail ? '  [' + detail + ']' : ''}`)
}

async function req(method, pathname, { auth = true, body, rawBody, timeout = 10000, extraHeaders = {} } = {}) {
  const ctl = new AbortController()
  const timer = setTimeout(() => ctl.abort(), timeout)
  try {
    const headers = { ...extraHeaders }
    if (auth) headers['X-Neko-Token'] = String(dev.token)
    if (body !== undefined) headers['Content-Type'] = 'application/json'
    const res = await fetch(base + pathname, {
      method, headers, body: rawBody !== undefined ? rawBody : (body === undefined ? undefined : JSON.stringify(body)), signal: ctl.signal,
    })
    const text = await res.text()
    let data = null
    try { data = JSON.parse(text) } catch {}
    return { status: res.status, data, text }
  } finally {
    clearTimeout(timer)
  }
}

function rawExchange(payload, waitMs = 8000) {
  return new Promise((resolve, reject) => {
    const started = Date.now()
    const s = net.createConnection({ host: dev.host, port })
    let buf = ''
    const timer = setTimeout(() => { s.destroy(); resolve({ buf, ms: Date.now() - started, closed: false }) }, waitMs)
    s.setEncoding('utf8')
    s.on('connect', () => { if (payload) s.write(payload) })
    s.on('data', d => { buf += d })
    s.on('end', () => { clearTimeout(timer); resolve({ buf, ms: Date.now() - started, closed: true }) })
    s.on('close', () => { clearTimeout(timer); resolve({ buf, ms: Date.now() - started, closed: true }) })
    s.on('error', e => { clearTimeout(timer); if (buf) resolve({ buf, ms: Date.now() - started, closed: true }); else reject(e) })
  })
}

try {
  const ping = await req('GET', '/v1/ping', { auth: false })
  check('ping public version=1.0.8', ping.status === 200 && ping.data && ping.data.version === '1.0.8' && ping.data.id === dev.id, String(ping.data && ping.data.version))

  const unauth = await req('GET', '/v1/status', { auth: false })
  check('missing token -> 401', unauth.status === 401 && unauth.data && unauth.data.error === 'UNAUTHORIZED')
  const wrong = await req('GET', '/v1/status', { auth: false, extraHeaders: { 'X-Neko-Token': '0'.repeat(32) } })
  check('wrong token -> 401', wrong.status === 401)

  const badJson = await req('POST', '/v1/act', { body: undefined, rawBody: '{', extraHeaders: { 'Content-Type': 'application/json' } })
  check('malformed JSON -> 400 INVALID_PARAM', badJson.status === 400 && badJson.data && badJson.data.error === 'INVALID_PARAM', `${badJson.status}`)

  const huge = await rawExchange(`POST /v1/act HTTP/1.1\r\nHost: x\r\nX-Neko-Token: ${dev.token}\r\nContent-Length: ${2 * 1024 * 1024 + 1}\r\n\r\n`)
  check('oversized body -> 413', /^HTTP\/1\.1 413 /.test(huge.buf), huge.buf.split('\r\n')[0])

  const slow = await rawExchange('GET /v1/status HTTP/1.1\r\nHost: x\r\n')
  check('slow header -> 408 within budget', /^HTTP\/1\.1 408 /.test(slow.buf) && slow.ms >= 4300 && slow.ms < 7500, `${slow.buf.split('\r\n')[0]} ${slow.ms}ms`)

  const started = Date.now()
  const script = await req('POST', '/v1/act', { body: { action: 'script', deadlineMs: 1000, steps: [
    { action: 'wait', ms: 700 }, { action: 'wait', ms: 700 }, { action: 'wait', ms: 100 },
  ] } })
  const elapsed = Date.now() - started
  const s = script.data || {}
  check('whole-script deadline stops at TIMEOUT', script.status === 200 && s.ok === false && s.executed === 2 && s.failedAt === 1 && s.steps && s.steps.length === 2 && s.steps[1].error === 'TIMEOUT' && s.steps[2] === undefined, `executed=${s.executed} failedAt=${s.failedAt} ${elapsed}ms`)
  check('deadline response arrives before client grace', elapsed < 1800, `${elapsed}ms`)

  const status = await req('GET', '/v1/status')
  check('status ok', status.status === 200 && status.data && status.data.ok === true)
  const st = status.data || {}
  if (st.root && st.root.granted === false) {
    const sh = await req('POST', '/v1/act', { body: { action: 'shell', cmd: 'id', deadlineMs: 10000 } })
    const d = sh.data || {}
    check('shell works with app uid when root unavailable', d.ok === true && d.usedRoot === false && typeof d.output === 'string' && /uid=\d+/.test(d.output) && !/uid=0\(/.test(d.output), `usedRoot=${d.usedRoot}`)
  } else {
    console.log('SKIP  shell app-uid fallback (root currently granted)')
  }

  const inject = await req('POST', '/v1/act', { body: { action: 'launch', package: 'com.example.app; id', deadlineMs: 5000 } })
  check('invalid package rejected before launch', inject.data && inject.data.ok === false && inject.data.error === 'INVALID_PARAM')

  if (st.screenOn === true && st.locked === false) {
    const hold = await req('POST', '/v1/act', { body: { action: 'keep_awake', enabled: true, timeoutMs: 90000, deadlineMs: 5000 } })
    const h = hold.data || {}
    check('explicit keep_awake 90s acquired', h.ok === true && h.held === true && h.remainingMs > 80000, `${h.remainingMs}ms`)
    await req('GET', '/v1/tree?max=2')
    const after = await req('GET', '/v1/status')
    const aw = (after.data && after.data.awake) || {}
    check('auto touch does not shorten explicit hold', aw.held === true && aw.remainingMs > 70000, `${aw.remainingMs}ms`)
    const rel = await req('POST', '/v1/act', { body: { action: 'keep_awake', enabled: false, deadlineMs: 5000 } })
    const r = rel.data || {}
    check('keep_awake enabled=false releases the lock', r.ok === true && r.held === false)
  } else {
    console.log(`SKIP  keep_awake explicit-vs-auto check (screenOn=${st.screenOn} locked=${st.locked}; unlock phone and rerun)`)
  }

  // UDP discovery must prove knowledge of the token over the exact nonce we sent.
  await new Promise(resolve => {
    const sock = dgram.createSocket({ type: 'udp4', reuseAddr: true })
    const nonce = crypto.randomBytes(16).toString('hex')
    let done = false
    const finish = () => { if (done) return; done = true; try { sock.close() } catch {}; resolve() }
    const timer = setTimeout(() => { check('discovery response authenticates with HMAC', false, 'no reply'); finish() }, 2500)
    sock.on('error', () => { clearTimeout(timer); check('discovery response authenticates with HMAC', false, 'socket error'); finish() })
    sock.on('message', buf => {
      const text = buf.toString('utf8')
      if (!text.startsWith('NEKOLINK_REPLY ')) return
      let o
      try { o = JSON.parse(text.slice('NEKOLINK_REPLY '.length)) } catch { return }
      if (o.id !== dev.id) return
      const expected = crypto.createHmac('sha256', String(dev.token)).update(nonce + '|' + o.id).digest('hex')
      const ok = o.service === 'nekolink' && o.nonce === nonce && typeof o.auth === 'string' && /^[0-9a-f]{64}$/i.test(o.auth) && crypto.timingSafeEqual(Buffer.from(o.auth, 'hex'), Buffer.from(expected, 'hex'))
      clearTimeout(timer)
      check('discovery response authenticates with HMAC', ok)
      finish()
    })
    sock.bind(0, () => {
      sock.send(Buffer.from(`NEKOLINK_DISCOVER 1.1.2 ${nonce}`), port, dev.host)
    })
  })
} catch (e) {
  check('regression run completed', false, e && e.message ? e.message : String(e))
}

const failed = results.filter(r => !r.ok)
console.log(`\n${results.length - failed.length}/${results.length} passed`)
process.exit(failed.length ? 1 : 0)
