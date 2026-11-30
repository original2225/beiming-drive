/**
 * 极简 markdown 渲染器。
 *
 * 为什么不用 marked / markdown-it：
 *  1. 构建环境拉 npm 依赖不稳定（这一轮 Docker 就在 maven/npm 上卡了半小时）；
 *  2. 引入库就要处理它的 XSS 默认策略，而文档内容来自用户上传，等于把安全
 *     责任外包给一个我不控制的依赖；
 *  3. 文档库实际只用了有限的语法子集（见下），够用的实现比完整规范好维护。
 *
 * ── 安全模型（最重要）──────────────────────────────
 * **先整体 HTML 转义，再往上贴标签。** 顺序反了就是 XSS。
 * 原文里的任何 `<iframe>`、`<script>`、`<img onerror=...>` 都会被转义成文本显示，
 * 绝不会被执行。需要「看起来像标签」的效果（比如 ::: tip 容器），
 * 由这个渲染器自己生成标签 —— 标签只来自我的代码，不来自文档内容。
 * 链接额外限制协议白名单（http/https/mailto/相对路径），挡掉 javascript:。
 *
 * ── 支持的语法 ────────────────────────────────────
 * 标题 #~######、粗体、斜体、行内代码、围栏代码块、表格、引用、
 * 有序/无序列表、水平线、链接（含文档内相对链接）、图片、
 * VitePress 的 ::: tip / warning / danger / info 容器。
 */

const ESC = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };

/** HTML 转义。所有来自文档的文本都必须先过这一关。 */
export function esc(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ESC[c]);
}

/**
 * 只放行安全协议。
 * 挡掉 javascript:/data:/vbscript: —— 链接文本可以随便写，但 href 必须干净。
 */
function safeUrl(u) {
  const s = String(u || '').trim();
  if (!s) return '';
  // 相对路径和锚点：交给上层解析，这里先放行
  if (/^(\/|\.\/|\.\.\/|#)/.test(s)) return s;
  if (/^(https?:|mailto:)/i.test(s)) return s;
  // 冒号前面的部分不是已知协议但像协议，就当危险链接拒掉
  if (/^[a-z][a-z0-9+.-]*:/i.test(s)) return '';
  return s;
}

/**
 * 受信任的可内嵌域名。
 *
 * 文档里出现 <iframe> 的地方只有 VitePress 时代的网易云播放器。
 * 整体转义后源码裸露在正文里等于把阅读体验毁掉（一长串属性糊在段落中间），
 * 但**绝不能因此放开任意 iframe** —— 文档内容来自用户上传，
 * 任意 iframe 等于允许嵌入钓鱼页/钓鱼表单。
 *
 * 因此只按「域名白名单 + src 协议白名单」还原，其余仍一律当文本显示。
 */
const IFRAME_HOSTS = ['music.163.com', 'open.spotify.com', 'player.bilibili.com', 'www.youtube.com', 'player.vimeo.com'];

/** 把一小段已转义的属性串还原成可读文本，只用于取 src/width/height。 */
function unescAttr(s) {
  return String(s || '')
    .replace(/&quot;/g, '"').replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&amp;/g, '&');
}

/**
 * 把 HTML 转义产物里符合白名单的 iframe 还原成真标签。
 *
 * 注意：必须在「整体转义之后」调用，且只能用白名单域名重建标签 ——
 * 只把原文里的 src 取出来重新拼一个我的 iframe，不直接反序列化原标签。
 *
 * 踩过的坑：src 里带查询串（`?type=2&id=...`）时，`&` 已被转义成 `&amp;`，
 * 用 `[^&]*` 匹配值会在第一个实体处截断、整条匹配失败。所以先把属性串
 * 小幅反解（只这一段，不注入 HTML），再按普通正则取值。
 */
function restoreEmbeds(escaped) {
  return escaped.replace(/&lt;iframe\b([\s\S]*?)&gt;\s*&lt;\/iframe&gt;/gi, (whole, attrs) => {
    const raw = unescAttr(attrs);
    const srcM = raw.match(/\bsrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))/i);
    if (!srcM) return whole;
    let src = (srcM[1] || srcM[2] || srcM[3] || '').trim();
    // 协议相对地址（//music.163.com/...）按 https 补全
    if (/^\/\//.test(src)) src = 'https:' + src;
    let u;
    try { u = new URL(src); } catch { return whole; }
    if (u.protocol !== 'https:' && u.protocol !== 'http:') return whole;
    if (!IFRAME_HOSTS.includes(u.hostname.toLowerCase())) return whole;

    const wM = raw.match(/\bwidth\s*=\s*["']?(\d+)/i);
    const hM = raw.match(/\bheight\s*=\s*["']?(\d+)/i);
    const w = Math.min(Number((wM && wM[1]) || 330), 660);
    const hgt = Math.min(Number((hM && hM[1]) || 86), 400);
    // referrerpolicy + allow 收紧：播放器不需要摄像头/麦克风/地理位置
    return `<iframe class="md-embed" src="${esc(u.href)}" width="${w}" height="${hgt}" `
      + `loading="lazy" referrerpolicy="no-referrer" allow="encrypted-media; fullscreen"></iframe>`;
  });
}
 /**
 * 行内渲染。输入是**已转义**的文本，所以这里只做标记替换，不会再碰 < >。
 * 处理顺序有讲究：行内代码先抽出来占位，否则代码里的 * _ 会被当成强调。
 */
function inline(text, ctx) {
  const codes = [];
  // 1. 行内代码 `x` → 先抽走，避免里面的符号被后续规则误伤
  let s = text.replace(/`([^`\n]+)`/g, (_, code) => {
    codes.push(code);
    return `\u0000C${codes.length - 1}\u0000`;
  });

  // 2. 图片 ![alt](src) —— 必须排在链接前面，否则 ![..] 的 ! 会留在外面
  s = s.replace(/!\[([^\]]*)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g, (_, alt, src) => {
    const url = ctx.resolveAsset ? ctx.resolveAsset(src) : safeUrl(src);
    if (!url) {
      // 找不到图不发 <img>：裂图看不出来是「本来就没图」还是「加载失败」，
      // 占位条至少把文件名留住，知道这里原本有什么。
      const name = String(src).split('/').pop();
      return `<span class="md-img-missing" title="${esc(src)}">🖼 ${esc(alt || name)}（图片未随文档入库）</span>`;
    }
    // loading=lazy：文档里图片多，一次全加载会拖慢首屏
    return `<img class="md-img" src="${esc(url)}" alt="${alt}" loading="lazy">`;
  });

  // 3. 链接 [text](href)
  s = s.replace(/\[([^\]]+)\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g, (_, label, href) => {
    const url = ctx.resolveLink ? ctx.resolveLink(href) : safeUrl(href);
    if (!url) return label;
    const ext = /^(https?:)/i.test(url);
    // 外链新窗口打开并加 noopener，防止被打开方拿到 window.opener
    return ext
      ? `<a href="${esc(url)}" target="_blank" rel="noopener noreferrer">${label}</a>`
      : `<a href="${esc(url)}" data-md-link="1">${label}</a>`;
  });

  // 4. 粗体 / 斜体。先粗后斜，否则 **x** 会被斜体规则拆坏
  s = s.replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>');
  s = s.replace(/(^|[^*])\*([^*\n]+)\*(?!\*)/g, '$1<em>$2</em>');

  // 5. 行内代码占位还原
  s = s.replace(/\u0000C(\d+)\u0000/g, (_, i) => `<code>${codes[Number(i)]}</code>`);
  return s;
}

/**
 * 剥掉文首的 YAML frontmatter。
 *
 * 文档库是从 VitePress 站搬来的，`index.md` 这种首页文件开头是
 * `--- layout: home / hero: ... / features: ... ---`，那是**站点配置**不是正文。
 * 不剥掉就会在阅读页里看到 `layout: home`、`hero:` 这类裸奔的键值对。
 *
 * 只在第一个非空行就是 `---` 时才剥，避免把正文里的水平线误当分隔符。
 * @returns {{ body: string, fm: string, hasFm: boolean }}
 */
export function splitFrontmatter(src) {
  const raw = String(src || '').replace(/^\uFEFF/, '');
  // 归一化换行：实测文档库里的 index.md 行尾是 `\r\r\n`（Windows 换行 + 搬运时
  // 又加了一层回车），只按 `\r?\n` 写正则会留下多余的 \r，整条 frontmatter 匹配不上。
  // 这里一次性把各种 \r 组合压成 \n，后面所有行级正则都按 LF 处理。
  const text = raw.replace(/\r+\n/g, '\n').replace(/\r/g, '\n');
  const m = text.match(/^\s*---[ \t]*\n([\s\S]*?)\n---[ \t]*(?:\n|$)/);
  if (!m) return { body: text, fm: '', hasFm: false };
  return { body: text.slice(m[0].length), fm: m[1], hasFm: true };
}

/**
 * 取 frontmatter 里某个顶层键（顶格 `key:`）下的整块内容。
 *
 * 不用正则 lookahead：在 `m` 模式下 `$` 会匹配行尾，块会在第一个子行就断掉
 * （踩过：hero 只能取到 name 那一行）。改成按缩进扫描 —— 子行都以空白开头，
 * 遇到第一个顶格行就是下一个顶层键，块到此结束。
 */
function fmBlock(fm, key) {
  const lines = String(fm || '').split('\n');
  const head = new RegExp('^' + key + ':[ \\t]*$');
  const start = lines.findIndex((l) => head.test(l));
  if (start < 0) return '';
  const out = [];
  for (let i = start + 1; i < lines.length; i++) {
    const l = lines[i];
    if (l && !/^\s/.test(l)) break; // 顶格行 = 下一个顶层键
    out.push(l);
  }
  return out.join('\n');
}

/** 取 `key: value` 里的标量值，去掉引号。 */
function fmScalar(text, key) {
  const m = text.match(new RegExp('^\\s*' + key + ':[ \\t]*(.+)$', 'm'));
  return m ? m[1].trim().replace(/^["']|["']$/g, '') : '';
}

/**
 * 把 VitePress 首页的 frontmatter 渲染成一张「站点首页」。
 *
 * 只取 hero(name/text/tagline/image) 与 features(icon/title/details) 两块 ——
 * 这是文档库里实际用到的全部字段，剩下的（theme 之类）属于 VitePress 内部细节，不展示。
 */
function renderHomePage(fm, ctx) {
  const hero = fmBlock(fm, 'hero');
  const features = fmBlock(fm, 'features');
  const name = fmScalar(hero, 'name');
  const text = fmScalar(hero, 'text');
  const tagline = fmScalar(hero, 'tagline');
  const imgSrc = fmScalar(hero, 'src');
  const img = imgSrc ? (ctx.resolveAsset ? ctx.resolveAsset(imgSrc) : '') : '';

  // actions: 每个列表项是一组 `theme/text/link`
  const actions = [];
  const actBlock = hero.split(/^\s*actions:\s*$/m)[1] || '';
  for (const chunk of actBlock.split(/^\s*-\s+/m).slice(1)) {
    const label = fmScalar(chunk, 'text');
    const link = fmScalar(chunk, 'link');
    if (!label) continue;
    const href = link ? (ctx.resolveLink ? ctx.resolveLink(link) : safeUrl(link)) : '';
    actions.push({ label, href });
  }

  // features: 每个列表项是一组 `icon/title/details`
  const feats = [];
  for (const chunk of features.split(/^\s*-\s+/m).slice(1)) {
    const title = fmScalar(chunk, 'title');
    if (!title) continue;
    feats.push({ icon: fmScalar(chunk, 'icon'), title, details: fmScalar(chunk, 'details') });
  }

  const out = ['<div class="md-home">'];
  out.push('<div class="md-hero">');
  if (img) out.push(`<img class="md-hero-img" src="${esc(img)}" alt="${esc(name)}" loading="lazy">`);
  if (name) out.push(`<h1 class="md-hero-name">${esc(name)}</h1>`);
  if (text) out.push(`<p class="md-hero-text">${esc(text)}</p>`);
  if (tagline) out.push(`<p class="md-hero-tag">${esc(tagline)}</p>`);
  if (actions.length) {
    out.push('<div class="md-hero-acts">'
      + actions.map((a) => (a.href
        ? `<a class="md-hero-act" href="${esc(a.href)}"${/^(https?:)/i.test(a.href) ? ' target="_blank" rel="noopener noreferrer"' : ' data-md-link="1"'}>${esc(a.label)}</a>`
        : `<span class="md-hero-act">${esc(a.label)}</span>`)).join('')
      + '</div>');
  }
  out.push('</div>');
  if (feats.length) {
    out.push('<div class="md-feats">' + feats.map((f) => (
      '<div class="md-feat">'
      + (f.icon ? `<div class="md-feat-i">${esc(f.icon)}</div>` : '')
      + `<div class="md-feat-t">${esc(f.title)}</div>`
      + (f.details ? `<div class="md-feat-d">${esc(f.details)}</div>` : '')
      + '</div>')).join('') + '</div>');
  }
  out.push('</div>');
  return out.join('\n');
}

/**
 * 把 markdown 文本渲染成 HTML 字符串。
 *
 * @param {string} src       原始 markdown（未转义）
 * @param {object} ctx       { resolveAsset(src), resolveLink(href), onAnchor(id) }
 * @returns {string} 可直接 v-html 的安全 HTML
 */
export function renderMarkdown(src, ctx = {}) {
  if (!src) return '';
  // 先剥 frontmatter：VitePress 的 index.md 开头是站点配置（layout/hero/features），
  // 那不是正文，直接渲染会在阅读页里露出一堆 `layout: home` 这样的键值。
  const { body, fm, hasFm } = splitFrontmatter(src);
  // layout: home 的单独渲染成首页（hero + 特性卡片），其余文档剥掉 frontmatter 照常渲染。
  if (hasFm && /^\s*layout:\s*home\s*$/m.test(fm)) return renderHomePage(fm, ctx);
  // 统一换行符：Windows 上传的 .md 是 \r\n，不归一化会让所有行级正则失效
  const lines = body.replace(/\r\n?/g, '\n').split('\n');
  const out = [];
  let i = 0;
  let slugSeq = 0;

  while (i < lines.length) {
    const line = lines[i];

    // ── 围栏代码块 ```lang ─────────────────────
    const fence = line.match(/^\s*```\s*([\w+-]*)\s*$/);
    if (fence) {
      const lang = fence[1] || '';
      const buf = [];
      i++;
      while (i < lines.length && !/^\s*```\s*$/.test(lines[i])) {
        buf.push(lines[i]);
        i++;
      }
      i++; // 跳过结束围栏
      const cls = lang ? ` class="lang-${esc(lang)}"` : '';
      out.push(`<pre class="md-pre"><code${cls}>${esc(buf.join('\n'))}</code></pre>`);
      continue;
    }

    // ── ::: tip / warning / danger / info 容器 ──
    const box = line.match(/^\s*:::\s*(tip|warning|danger|info|details)\s*(.*)$/);
    if (box) {
      const kind = box[1];
      const title = box[2] ? esc(box[2]) : '';
      const buf = [];
      i++;
      while (i < lines.length && !/^\s*:::\s*$/.test(lines[i])) {
        buf.push(lines[i]);
        i++;
      }
      i++;
      const body = renderMarkdown(buf.join('\n'), ctx);
      const label = title || { tip: '提示', warning: '注意', danger: '警告', info: '说明', details: '详情' }[kind];
      out.push(`<div class="md-box md-${kind}"><div class="md-box-t">${label}</div>${body}</div>`);
      continue;
    }

    // ── 标题 ──────────────────────────────────
    const h = line.match(/^(#{1,6})\s+(.*)$/);
    if (h) {
      const lv = h[1].length;
      const id = `h${slugSeq++}`;
      // 记下锚点，前端做「目录跳转」时要用
      if (ctx.onAnchor) ctx.onAnchor({ id, level: lv, text: h[2] });
      out.push(`<h${lv} id="${id}" class="md-h">${inline(esc(h[2]), ctx)}</h${lv}>`);
      i++;
      continue;
    }

    // ── 表格：表头行 + 分隔行 ──────────────────
    if (/^\s*\|/.test(line) && /^\s*\|?[\s:|-]+\|[\s:|-]*$/.test(lines[i + 1] || '')) {
      const head = splitRow(line);
      i += 2;
      const rows = [];
      while (i < lines.length && /^\s*\|/.test(lines[i])) {
        rows.push(splitRow(lines[i]));
        i++;
      }
      const th = head.map((c) => `<th>${inline(esc(c), ctx)}</th>`).join('');
      const tb = rows.map((r) =>
        `<tr>${r.map((c) => `<td>${inline(esc(c), ctx)}</td>`).join('')}</tr>`).join('');
      out.push(`<div class="md-tablewrap"><table class="md-table"><thead><tr>${th}</tr></thead><tbody>${tb}</tbody></table></div>`);
      continue;
    }

    // ── 水平线 ────────────────────────────────
    if (/^\s*([-*_])\s*\1\s*\1[\s\-*_]*$/.test(line)) {
      out.push('<hr class="md-hr">');
      i++;
      continue;
    }

    // ── 引用 > ────────────────────────────────
    if (/^\s*>/.test(line)) {
      const buf = [];
      while (i < lines.length && /^\s*>/.test(lines[i])) {
        buf.push(lines[i].replace(/^\s*>\s?/, ''));
        i++;
      }
      out.push(`<blockquote class="md-quote">${renderMarkdown(buf.join('\n'), ctx)}</blockquote>`);
      continue;
    }

    // ── 列表（有序/无序，允许一层缩进嵌套）────
    const li = line.match(/^(\s*)([-*+]|\d+[.)])\s+(.*)$/);
    if (li) {
      const ordered = /\d/.test(li[2]);
      const tag = ordered ? 'ol' : 'ul';
      const items = [];
      let baseIndent = li[1].length;
      let cur = null;
      while (i < lines.length) {
        const m = lines[i].match(/^(\s*)([-*+]|\d+[.)])\s+(.*)$/);
        if (!m) {
          // 空行可能是列表项内的段落，继续吃；彻底不是列表就停
          if (lines[i].trim() === '' && i + 1 < lines.length &&
              /^(\s*)([-*+]|\d+[.)])\s+/.test(lines[i + 1])) { i++; continue; }
          break;
        }
        const indent = m[1].length;
        const text = m[3];
        if (indent > baseIndent) {
          // 缩进更深 → 挂到上一个项的子列表里
          if (!cur) { cur = [text]; items.push(cur); }
          else cur.push(text);
        } else {
          cur = [text];
          items.push(cur);
        }
        i++;
      }
      // 第一行是父项，其余同缩进的是兄弟项 —— 这里简化处理：按深度分组进子列表
      const html = items.map((group) => {
        const [first, ...rest] = group;
        const sub = rest.length
          ? `<ul class="md-ul">${rest.map((t) => `<li>${inline(esc(t), ctx)}</li>`).join('')}</ul>`
          : '';
        return `<li>${inline(esc(first), ctx)}${sub}</li>`;
      }).join('');
      out.push(`<${tag} class="md-${tag}">${html}</${tag}>`);
      continue;
    }

    // ── 空行 ──────────────────────────────────
    if (line.trim() === '') { i++; continue; }

    // ── 普通段落：吃到空行或下一个块级元素 ────
    const buf = [];
    while (i < lines.length && lines[i].trim() !== '' &&
           !/^\s*(```|#{1,6}\s|>|\||:::)/.test(lines[i]) &&
           !/^(\s*)([-*+]|\d+[.)])\s+/.test(lines[i])) {
      buf.push(lines[i]);
      i++;
    }
    if (buf.length) {
      // 行尾两个空格是硬换行（markdown 规范），这里统一按 <br> 处理更符合直觉
      const joined = buf.join('\n')
        .split(/\n/)
        .map((l) => (/ {2,}$/.test(l) ? inline(esc(l.replace(/ {2,}$/, '')), ctx) + '<br>' : inline(esc(l), ctx)))
        .join('\n');
      // 单独成行的 <iframe>（VitePress 时代的网易云播放器）在这里还原。
      // 放在段落层而不是 inline 里：整段已转义完，restoreEmbeds 只按白名单重建标签，
      // 不会把文档里任意 HTML 放行。
      out.push(`<p class="md-p">${restoreEmbeds(joined)}</p>`);
    }
  }
  return out.join('\n');
}

/** 拆表格行：去掉首尾竖线，按未转义的 | 分割 */
function splitRow(line) {
  const s = line.trim().replace(/^\|/, '').replace(/\|$/, '');
  return s.split('|').map((c) => c.trim());
}
