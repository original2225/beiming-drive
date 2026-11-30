/**
 * 本机多线程下载器（外部程序）桥接。
 *
 * 定位：**云盘只管存、分享、发链接；下载这件事交给外部程序。**
 * 所以这里不是「内置下载器」，而是把一条下载地址推给用户电脑上已经开着的
 * 下载器（Gopeed 等），由它去多线程拉。
 *
 * 为什么走 HTTP API 而不是自定义协议 / 浏览器扩展：
 *  - Gopeed 自带 REST API（默认 `http://127.0.0.1:9999`），它的 HTTP 服务外面包了一层
 *    `gorilla/handlers.CORS`，`AllowedOrigins: *`、`AllowedHeaders` 里含 `X-Api-Token`，
 *    所以网页直接 fetch 就能过预检，不需要扩展、不需要本地助手进程。
 *  - 自定义协议（`gopeed://`）Gopeed 没注册，浏览器也拦不住误触。
 *
 * 配置存在 localStorage：Token 是本机的东西，跟着浏览器/设备走，不往服务端存。
 */

const KEY = 'drive_downloader'
const DEFAULT_BASE = 'http://127.0.0.1:9999'

function normalizeBase(b) {
  let s = (b || '').trim()
  if (!s) return ''
  if (!/^https?:\/\//i.test(s)) s = 'http://' + s
  return s.replace(/\/+$/, '')
}

export function getCfg() {
  let raw = {}
  try { raw = JSON.parse(localStorage.getItem(KEY) || '{}') || {} } catch (e) { raw = {} }
  return {
    base: raw.base === '' ? '' : normalizeBase(raw.base || DEFAULT_BASE),
    token: raw.token || '',
  }
}

export function saveCfg(cfg) {
  const next = { base: normalizeBase(cfg.base), token: (cfg.token || '').trim() }
  localStorage.setItem(KEY, JSON.stringify(next))
  return next
}

export function isConfigured() {
  return !!getCfg().base
}

function headers(token) {
  const h = { 'Content-Type': 'application/json' }
  // Gopeed 认 X-Api-Token（也认 Authorization: Bearer）。token 留空就不带 ——
  // 关掉了 API Token 的实例收到空头会走别的鉴权分支，干脆不发。
  if (token) h['X-Api-Token'] = token
  return h
}

/** 把 fetch 的各种失败翻译成「下一步该干嘛」，别把 TypeError: Failed to fetch 甩给用户。 */
function explain(e, base) {
  if (e && e.name === 'AbortError') {
    return new Error(`本机下载器没响应（${base}）。它可能卡住了，重启一下 Gopeed 再试。`)
  }
  if (e instanceof TypeError) {
    return new Error(
      `连不上本机下载器（${base}）。检查三件事：Gopeed 是否开着、` +
      `Gopeed 设置里「API 服务」是否已开启、端口是否与这里填的一致。` +
      `如果本页是用局域网 IP 打开的，换成 http://127.0.0.1:8140 打开再试（浏览器默认不许网页跨到本机端口）。`
    )
  }
  return e
}

async function call(path, { method = 'GET', body, cfg } = {}) {
  const c = cfg || getCfg()
  if (!c.base) throw new Error('还没配置本机下载器，先去「设置 → 传输」填一下地址。')
  const ctrl = new AbortController()
  const timer = setTimeout(() => ctrl.abort(), 8000)
  let res
  try {
    res = await fetch(c.base + path, {
      method,
      headers: headers(c.token),
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: ctrl.signal,
    })
  } catch (e) {
    throw explain(e, c.base)
  } finally {
    clearTimeout(timer)
  }
  if (res.status === 401 || res.status === 403) {
    throw new Error('下载器拒绝了请求：API Token 不对（在 Gopeed 设置里复制一份填到这边）。')
  }
  let json = null
  try { json = await res.json() } catch (e) { json = null }
  if (!res.ok) {
    throw new Error(`下载器返回 ${res.status}${json && json.msg ? '：' + json.msg : ''}`)
  }
  if (json && typeof json.code === 'number' && json.code !== 0) {
    throw new Error(json.msg || `下载器拒绝了任务（code ${json.code}）`)
  }
  return json
}

/** 连一下 /api/v1/info，返回版本号。设置页的「测试连接」用它。 */
export async function testConn(cfg) {
  const json = await call('/api/v1/info', { cfg })
  const info = (json && json.data) || {}
  return { version: info.version || '', runtime: info.runtime || '' }
}

/**
 * 推送任务。
 *
 * 单个走 `POST /api/v1/tasks`，多个走 `POST /api/v1/tasks/batch`。
 * 文件名不显式传：云盘的下载接口都带 `Content-Disposition: filename*=UTF-8''…`，
 * 下载器自己会取；批量接口的 opts 是所有任务共用的，塞 name 会把一批文件改成同名。
 *
 * @param {{url: string, name?: string}[]} list
 * @returns {Promise<{ok: number, failed: {name: string, reason: string}[]}>}
 */
export async function pushTasks(list) {
  const items = (list || []).filter(x => x && x.url)
  if (!items.length) return { ok: 0, failed: [] }
  const cfg = getCfg()

  if (items.length === 1) {
    const it = items[0]
    const opts = it.name ? { name: it.name } : undefined
    await call('/api/v1/tasks', { method: 'POST', body: { req: { url: it.url }, ...(opts ? { opts } : {}) }, cfg })
    return { ok: 1, failed: [] }
  }

  // 批量接口是一次请求，要么全成功要么整批失败；失败时逐个重试，
  // 才能告诉用户「哪几个没进去」，而不是「失败了」四个字。
  try {
    await call('/api/v1/tasks/batch', {
      method: 'POST',
      body: { reqs: items.map(x => ({ url: x.url })) },
      cfg,
    })
    return { ok: items.length, failed: [] }
  } catch (e) {
    const failed = []
    let ok = 0
    for (const it of items) {
      try {
        const opts = it.name ? { name: it.name } : undefined
        await call('/api/v1/tasks', {
          method: 'POST',
          body: { req: { url: it.url }, ...(opts ? { opts } : {}) },
          cfg,
        })
        ok++
      } catch (e2) {
        failed.push({ name: it.name || it.url, reason: e2.message || String(e2) })
      }
    }
    if (ok === 0 && failed.length === items.length) throw new Error(failed[0].reason)
    return { ok, failed }
  }
}
