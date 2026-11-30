<template>
  <div class="page docs-page">
    <h2>文档库</h2>
    <p class="muted sub">左侧是目录，右侧是正文。内容直接读网盘里的文件，改完刷新就是最新版。</p>

    <!-- 骨架屏：两个栏位都先给形状 -->
    <div v-if="loading" class="docs-body">
      <aside class="docs-side card sk">
        <div v-for="n in 6" :key="n" class="sk-line" :class="n % 3 ? 'w70' : 'w40'"></div>
      </aside>
      <section class="docs-main card sk">
        <div class="sk-line w40"></div>
        <div class="sk-line w90"></div>
        <div class="sk-line w90"></div>
        <div class="sk-line w70"></div>
      </section>
    </div>

    <!-- 没有文档库目录：给出是什么、怎么建，而不是空白 -->
    <div v-else-if="!tree" class="empty">
      网盘里还没有「文档库」目录。<br>
      <span class="muted">在文件列表里新建一个名为「文档库」的文件夹，把 .md 放进去就会出现在这里。</span>
    </div>

    <div v-else class="docs-body">
      <!-- 左栏：目录树 -->
      <aside class="docs-side card">
        <div class="side-head">
          <span class="side-title">{{ tree.name }}</span>
          <span class="muted side-count">{{ docCount }} 篇</span>
        </div>
        <DocNode v-for="n in tree.children" :key="n.id" :node="n" :depth="0"
                 :active-id="cur?.id" @open="open" />
      </aside>

      <!-- 右栏：正文 -->
      <section class="docs-main card">
        <template v-if="cur">
          <div class="doc-head">
            <nav class="crumbs muted">
              <!-- 分隔符只在中间插，且单独成节点：写进 span 文本会让
                   取 textContent 的验收脚本读到重复的「/」 -->
              <template v-for="(c, i) in crumbs" :key="i">
                <span class="crumb">{{ c }}</span>
                <span v-if="i < crumbs.length - 1" class="sep">/</span>
              </template>
            </nav>
            <button class="btn btn-sm" @click="showToc = !showToc" v-if="anchors.length">
              {{ showToc ? '收起目录' : '本页目录' }}
            </button>
          </div>

          <div v-if="showToc && anchors.length" class="toc">
            <a v-for="a in anchors" :key="a.id" :href="'#' + a.id"
               :class="'toc-l' + a.level" @click.prevent="jump(a.id)">{{ a.text }}</a>
          </div>

          <article class="md-body" v-html="html" @click="onClick"></article>

          <div v-if="!html && !docLoading" class="empty">这篇是空的</div>
        </template>
        <div v-else class="empty">左边选一篇看看</div>
      </section>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, defineComponent, h } from 'vue'
import { api } from '../api.js'
import { getToken } from '../api.js'
import { renderMarkdown } from '../markdown.js'

const loading = ref(true)
const docLoading = ref(false)
const tree = ref(null)
const cur = ref(null)      // { id, name }
const html = ref('')
const anchors = ref([])
const showToc = ref(false)
const pathMap = ref({})    // 相对路径 → { id, name }，给文档内相对链接跳转用
const imgMap = ref({})     // 图片文件名 → 节点，给文档里的图片换真地址

/** 拍平整棵树，方便按路径/名字查找 */
function flatten(node, acc = []) {
  for (const c of node.children || []) {
    if (c.kind === 'dir') flatten(c, acc)
    else acc.push(c)
  }
  return acc
}

const docCount = computed(() => (tree.value ? flatten(tree.value).length : 0))

const crumbs = computed(() => {
  if (!cur.value || !tree.value) return []
  const out = []
  const walk = (n, trail) => {
    if (n.id === cur.value.id) { out.push(...trail, n.name); return true }
    for (const c of n.children || []) {
      if (walk(c, [...trail, n.name])) return true
    }
    return false
  }
  walk(tree.value, [])
  return out
})

/** 递归渲染目录树的子组件。放在同一个文件里，省得为一个纯展示组件单开文件。 */
const DocNode = defineComponent({
  name: 'DocNode',
  props: { node: Object, depth: Number, activeId: Number },
  emits: ['open'],
  setup(props, { emit }) {
    const open = ref(props.depth < 1)  // 一级默认展开，深层收起
    return () => {
      const n = props.node
      if (n.kind === 'dir') {
        return h('div', { class: 'node-dir' }, [
          h('div', {
            class: ['node-row', 'is-dir', { open: open.value }],
            style: { paddingLeft: props.depth * 12 + 6 + 'px' },
            onClick: () => (open.value = !open.value),
          }, [
            h('span', { class: 'caret' }, open.value ? '▾' : '▸'),
            h('span', { class: 'node-name' }, n.name),
          ]),
          open.value ? h('div', { class: 'node-kids' },
            n.children.map((c) => h(DocNode, {
              key: c.id, node: c, depth: props.depth + 1,
              activeId: props.activeId,
              onOpen: (leaf) => emit('open', leaf),
            }))) : null,
        ])
      }
      return h('div', {
        class: ['node-row', 'is-doc', { on: props.activeId === n.id }],
        style: { paddingLeft: props.depth * 12 + 18 + 'px' },
        onClick: () => emit('open', n),
      }, [h('span', { class: 'node-name' }, n.name)])
    }
  },
})

/** 按文档里的相对链接找目标文件：
 *  /1-基本信息/1.6-如何加速下载云盘资源  → 找名为「1.6-如何加速下载云盘资源.md」的节点 */
function resolveLink(href) {
  if (!href) return ''
  if (/^(https?:|mailto:)/i.test(href)) return href
  const clean = href.replace(/^[./]+/, '').replace(/\/$/, '')
  const last = clean.split('/').pop()
  const hit = pathMap.value[clean] || pathMap.value[last]
  if (hit) return '#doc-' + hit.id
  return ''   // 找不到就退化成纯文本，别给一个点了没反应的链接
}

/**
 * 图片地址解析。
 *
 * 文档是从 VitePress 站搬来的，图片写的是站点绝对路径 /img/xxx.webp，
 * 而网盘里并没有这个目录 —— 直接渲染就是满屏裂图。这里按文件名去图片索引里找，
 * 找到就换成 preview 接口的真地址；找不到**不发 <img>**，由调用方渲染成
 * 带名字的占位条，这样至少知道「这里原本有张图」，而不是一个看不出来坏没坏的破图。
 *
 * 必须带 access_token：<img> 发不了 Authorization 头（拦截器全局支持这个参数）。
 */
function resolveAsset(src) {
  if (!src) return ''
  if (/^(https?:)/i.test(src)) return src
  const name = src.split('/').pop()
  const hit = imgMap.value[name] || imgMap.value[src]
  if (!hit) return ''
  return `/api/v1/files/${hit.id}/preview?access_token=${encodeURIComponent(getToken())}`
}

function buildPathMap(node, trail = []) {
  for (const c of node.children || []) {
    if (c.kind === 'dir') buildPathMap(c, [...trail, c.name])
    else {
      const bare = c.name.replace(/\.(md|markdown|txt)$/i, '')
      const full = [...trail, bare].join('/')
      pathMap.value[full] = c
      pathMap.value[bare] = pathMap.value[bare] || c
      // 图片单独建一份索引：文档里写的是 /img/xxx.webp，网盘里按文件名找
      if (/\.(webp|png|jpe?g|gif)$/i.test(c.name)) imgMap.value[c.name] = c
    }
  }
}

async function open(node) {
  if (!node || node.kind === 'dir') return
  cur.value = node
  docLoading.value = true
  anchors.value = []
  showToc.value = false
  html.value = ''
  try {
    // 正文走 preview 接口：它已经做了 PREVIEW 权限校验和 MIME 白名单。
    // 图片/视频这类拿不到 Authorization 头，用 access_token 查询参数
    // （拦截器全局支持这个参数，不需要另开鉴权旁路）。
    const res = await fetch(`/api/v1/files/${node.id}/preview?access_token=${encodeURIComponent(getToken())}`)
    if (!res.ok) throw new Error('读取失败 ' + res.status)
    const text = await res.text()
    // md/txt 才渲染；pdf/html 之类直接给个下载入口，不在这里当页面塞进去
    if (/\.(md|markdown|txt)$/i.test(node.name)) {
      html.value = renderMarkdown(text, {
        resolveLink,
        resolveAsset,
        onAnchor: (a) => anchors.value.push(a),
      })
    } else {
      html.value = `<p class="md-p muted">这个格式不支持在线阅读，点下面的按钮打开。</p>`
    }
  } catch (e) {
    html.value = `<p class="md-p">读不出来：${e.message}</p>`
  } finally {
    docLoading.value = false
  }
}

/** 正文里的相对链接点一下 → 切到那篇；外链已由渲染器加 target=_blank */
function onClick(e) {
  const a = e.target.closest('a[data-md-link]')
  if (!a) return
  e.preventDefault()
  const href = a.getAttribute('href')
  if (!href.startsWith('#doc-')) return
  const id = Number(href.slice(5))
  const all = flatten(tree.value)
  const target = all.find((n) => n.id === id)
  if (target) open(target)
}

function jump(id) {
  const el = document.getElementById(id)
  if (el) el.scrollIntoView({ block: 'start', behavior: 'smooth' })
}

onMounted(async () => {
  try {
    tree.value = await api.docTree()
    if (tree.value) {
      buildPathMap(tree.value)
      // 默认打开第一篇，省掉一次点击
      const first = flatten(tree.value)[0]
      if (first) open(first)
    }
  } catch (e) { /* 走 empty 分支 */ } finally {
    loading.value = false
  }
})
</script>

<style scoped>
.docs-body {
  display: grid;
  grid-template-columns: minmax(200px, 260px) 1fr;
  gap: 16px;
  align-items: start;
}
.docs-page {
  /* 上下内边距各页自留，左右走全局 --page-pad（随窗口 clamp，侧栏收放不跳档）。
     宽度上限与居中也由 styles/page-layout.css 统一给，这里不重复写。 */
  padding: 30px var(--page-pad, 34px) 48px;
  flex: 1; display: flex; flex-direction: column; overflow-y: auto; min-height: 0;
}
/* 窄屏：目录折到上面，正文占满 —— 手机上左右分栏会把正文挤成一条 */
@media (max-width: 780px) {
  .docs-body { grid-template-columns: 1fr; }
}

.docs-side { padding: 10px 6px 12px; max-height: calc(100vh - 200px); overflow-y: auto; }
.side-head {
  display: flex; align-items: baseline; justify-content: space-between;
  padding: 4px 10px 8px; border-bottom: 1px solid var(--border, rgba(128,128,128,.18));
  margin-bottom: 6px;
}
.side-title { font-weight: 600; font-size: 13.5px; }
.side-count { font-size: 12px; }

.node-row {
  display: flex; align-items: center; gap: 5px;
  padding: 5.5px 8px; border-radius: 6px; cursor: pointer;
  font-size: 13px; line-height: 1.45; user-select: none;
}
.node-row:hover { background: var(--hover, rgba(128,128,128,.1)); }
.node-row.is-doc.on { background: var(--accent-soft, rgba(90,140,255,.14)); font-weight: 600; }
.caret { width: 10px; flex: none; font-size: 10px; opacity: .65; }
.node-name { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.docs-main { padding: 18px 22px 26px; min-height: 320px; }
.doc-head {
  display: flex; align-items: center; justify-content: space-between;
  gap: 12px; margin-bottom: 8px;
}
.crumbs { font-size: 12.5px; }
.crumbs .sep { margin: 0 5px; opacity: .5; }
.crumbs .crumb { color: inherit; }

/* 正文排版：只做「读起来舒服」的最小集，不覆盖全局主题色 */
.md-body { font-size: 14px; line-height: 1.75; }
.md-body :deep(.md-h) { scroll-margin-top: 12px; }
.md-body :deep(h1) { font-size: 22px; margin: 4px 0 14px; }
.md-body :deep(h2) { font-size: 17.5px; margin: 24px 0 10px; padding-bottom: 6px;
  border-bottom: 1px solid var(--border, rgba(128,128,128,.16)); }
.md-body :deep(h3) { font-size: 15.5px; margin: 18px 0 8px; }
.md-body :deep(h4), .md-body :deep(h5), .md-body :deep(h6) { font-size: 14px; margin: 14px 0 6px; }
.md-body :deep(.md-p) { margin: 9px 0; }
.md-body :deep(.md-ul), .md-body :deep(.md-ol) { margin: 9px 0; padding-left: 22px; }
.md-body :deep(.md-ul) { list-style: disc; }
.md-body :deep(.md-ol) { list-style: decimal; }
.md-body :deep(li) { margin: 4px 0; }

.md-body :deep(.md-pre) {
  margin: 12px 0; padding: 12px 14px; border-radius: 8px; overflow-x: auto;
  background: var(--code-bg, rgba(128,128,128,.1)); font-size: 13px; line-height: 1.6;
}
.md-body :deep(.md-pre code) { font-family: ui-monospace, Consolas, monospace; }
.md-body :deep(code) {
  padding: 1.5px 5px; border-radius: 4px; font-size: .92em;
  background: var(--code-bg, rgba(128,128,128,.13));
  font-family: ui-monospace, Consolas, monospace;
}

.md-body :deep(.md-quote) {
  margin: 12px 0; padding: 8px 14px; border-left: 3px solid var(--border, rgba(128,128,128,.35));
  color: var(--muted-foreground, #777);
}

/* 表格：窄容器要能横向滚，别把正文撑破 */
.md-body :deep(.md-tablewrap) { overflow-x: auto; margin: 12px 0; }
.md-body :deep(.md-table) { border-collapse: collapse; width: 100%; font-size: 13.5px; }
.md-body :deep(.md-table th), .md-body :deep(.md-table td) {
  border: 1px solid var(--border, rgba(128,128,128,.22)); padding: 7px 10px; text-align: left;
}
.md-body :deep(.md-table th) { background: var(--thead-bg, rgba(128,128,128,.08)); font-weight: 600; }

/* ::: 容器 */
.md-body :deep(.md-box) {
  margin: 12px 0; padding: 10px 14px; border-radius: 8px;
  border-left: 3px solid var(--border, rgba(128,128,128,.3));
  background: var(--box-bg, rgba(128,128,128,.06)); font-size: 13.5px;
}
.md-body :deep(.md-box-t) { font-weight: 600; margin-bottom: 4px; font-size: 13px; }
.md-body :deep(.md-tip) { border-left-color: #3b82f6; }
.md-body :deep(.md-warning) { border-left-color: #f59e0b; }
.md-body :deep(.md-danger) { border-left-color: #ef4444; }
.md-body :deep(.md-info) { border-left-color: #10b981; }

.md-body :deep(.md-img) { max-width: 100%; border-radius: 6px; margin: 8px 0; display: block; }

/* 白名单内嵌播放器：给个圆角和边框，免得白框直接糊在正文里 */
.md-body :deep(.md-embed) {
  display: block; margin: 12px 0; border: 1px solid var(--border, rgba(128,128,128,.22));
  border-radius: 8px; max-width: 100%;
}
.md-body :deep(.md-hr) { border: 0; border-top: 1px solid var(--border, rgba(128,128,128,.2)); margin: 18px 0; }

/* VitePress 首页（layout: home）的还原样式：hero + 特性网格。
   index.md 原本是站点首页，不渲染这些字段就只剩一片空白。 */
.md-body :deep(.md-home) { padding: 6px 0 10px; }
.md-body :deep(.md-hero) { text-align: center; padding: 18px 12px 26px; }
.md-body :deep(.md-hero-img) {
  max-width: 150px; max-height: 150px; margin: 0 auto 14px; display: block; border-radius: 12px;
}
.md-body :deep(.md-hero-name) { font-size: 30px; margin: 0 0 8px; letter-spacing: .5px; }
.md-body :deep(.md-hero-text) { font-size: 17px; margin: 4px 0; }
.md-body :deep(.md-hero-tag) { font-size: 13.5px; margin: 6px 0 0; color: var(--muted-foreground, #888); }
.md-body :deep(.md-hero-acts) { display: flex; gap: 10px; justify-content: center; flex-wrap: wrap; margin-top: 18px; }
.md-body :deep(.md-hero-act) {
  display: inline-block; padding: 8px 18px; border-radius: 8px; font-size: 13.5px;
  border: 1px solid var(--border, rgba(128,128,128,.3));
  background: var(--accent-soft, rgba(90,140,255,.14)); color: inherit; text-decoration: none;
}
.md-body :deep(.md-hero-act:hover) { filter: brightness(.96); }
.md-body :deep(.md-feats) {
  /* 上限两列：正文栏宽约 700px 时若按 210px 自动填会排成 3 列，
     4 张卡片就变成 3+1、第二行空两格，看着像少了一块。
     用 280px 下限把它压成 2×2，空位对称。 */
  display: grid; grid-template-columns: repeat(auto-fill, minmax(280px, 1fr)); gap: 12px;
  margin-top: 6px;
}
/* 窄屏（手机/小窗）单列，卡片不会被挤成一条 */
@media (max-width: 900px) {
  .md-body :deep(.md-feats) { grid-template-columns: 1fr; }
}
.md-body :deep(.md-feat) {
  padding: 14px 16px; border-radius: 10px;
  border: 1px solid var(--border, rgba(128,128,128,.18));
  background: var(--box-bg, rgba(128,128,128,.05));
}
.md-body :deep(.md-feat-i) { font-size: 22px; margin-bottom: 6px; }
.md-body :deep(.md-feat-t) { font-weight: 600; font-size: 14px; margin-bottom: 4px; }
.md-body :deep(.md-feat-d) { font-size: 12.8px; line-height: 1.6; color: var(--muted-foreground, #888); }

/* 图片缺失占位：做得像「一条说明」，不像故障 */
.md-body :deep(.md-img-missing) {
  display: inline-block; margin: 4px 0; padding: 4px 9px; border-radius: 5px;
  border: 1px dashed var(--border, rgba(128,128,128,.4));
  color: var(--muted-foreground, #888); font-size: 12.5px;
}

.toc {
  display: flex; flex-direction: column; gap: 2px;
  padding: 10px 12px; margin-bottom: 14px;
  border-left: 2px solid var(--border, rgba(128,128,128,.25));
  font-size: 12.5px;
}
.toc a { color: var(--muted-foreground, #888); text-decoration: none; padding: 2px 0; }
.toc a:hover { color: var(--foreground, inherit); }
.toc-l2 { padding-left: 10px; }
.toc-l3 { padding-left: 20px; }
.toc-l4, .toc-l5, .toc-l6 { padding-left: 30px; }

.sk-line { height: 12px; border-radius: 4px; background: var(--border, rgba(128,128,128,.2)); margin: 9px 10px; }

</style>

<!-- 2026-11-30 精致化：上面那套是「能用」，这一块是「愿意在里面读」。
     只覆盖排版与留白，不碰全局主题 token，所以换主题时不用改这里。 -->
<style scoped>
.docs-page { padding-top: 26px; }
.docs-page > h2 { font-size: 19px; letter-spacing: .6px; margin: 0 0 6px; }
.docs-page > .sub { margin: 0 0 18px; font-size: 12.8px; }

.docs-body { gap: 20px; grid-template-columns: minmax(224px, 272px) minmax(0, 1fr); }

/* 左栏：粘住。长文往下滚时目录不动，这是阅读页最该有的一条 */
.docs-side {
  position: sticky; top: 10px;
  max-height: calc(100vh - 130px);
  padding: 6px 6px 14px;
  box-shadow: 0 1px 3px rgba(31, 36, 48, .05);
}
.side-head { padding: 9px 12px 10px; margin-bottom: 4px; }
.side-title { font-size: 14px; letter-spacing: .3px; }
.side-count { font-size: 11.5px; }
.node-row { padding: 6px 10px; border-radius: 7px; font-size: 13px; transition: background .12s ease; }
.node-row.is-doc.on { position: relative; }
/* 选中项左侧一条墨线：比整块底色安静，翻目录时不刺眼 */
.node-row.is-doc.on::before {
  content: ''; position: absolute; left: 1px; top: 50%; transform: translateY(-50%);
  width: 2px; height: 15px; border-radius: 2px; background: currentColor; opacity: .5;
}

/* 正文：限宽 + 大留白。行宽超过 80 个汉字，眼睛回行就找不到位置 */
.docs-main { padding: 34px 44px 52px; min-height: 420px; }
.md-body {
  max-width: 728px; margin: 0 auto;
  font-size: 15px; line-height: 1.88; letter-spacing: .1px;
}
.md-body :deep(h1) { font-size: 25px; line-height: 1.35; margin: 2px 0 18px; letter-spacing: .4px; }
.md-body :deep(h2) { font-size: 18.5px; margin: 34px 0 12px; padding-bottom: 8px; }
.md-body :deep(h3) { font-size: 16px; margin: 24px 0 8px; }
.md-body :deep(h2), .md-body :deep(h3) { letter-spacing: .2px; }
.md-body :deep(.md-p) { margin: 12px 0; }
.md-body :deep(.md-ul), .md-body :deep(.md-ol) { margin: 12px 0; padding-left: 24px; }
.md-body :deep(li) { margin: 5px 0; }
.md-body :deep(li > .md-p) { margin: 4px 0; }

/* 行内代码与代码块：底色比正文淡一档，边框几乎没有，像纸上的铅笔框 */
.md-body :deep(code) {
  padding: 1.5px 5px; border-radius: 4px; font-size: .88em;
  background: rgba(31, 36, 48, .055);
}
.md-body :deep(.md-pre) {
  margin: 16px 0; padding: 14px 16px; border-radius: 9px;
  background: rgba(31, 36, 48, .045);
  overflow-x: auto; line-height: 1.7;
}
.md-body :deep(.md-pre code) { background: none; padding: 0; font-size: 12.8px; }

.md-body :deep(.md-quote) {
  margin: 16px 0; padding: 10px 16px; border-radius: 0 6px 6px 0;
  border-left: 3px solid rgba(31, 36, 48, .22);
  background: rgba(31, 36, 48, .035);
  color: inherit; opacity: .92;
}
.md-body :deep(table) {
  width: 100%; margin: 18px 0; border-collapse: collapse; font-size: 13.5px;
}
.md-body :deep(th), .md-body :deep(td) {
  padding: 8px 12px; border-bottom: 1px solid var(--border, rgba(128,128,128,.2));
  text-align: left; vertical-align: top;
}
.md-body :deep(th) { font-weight: 600; background: rgba(31, 36, 48, .035); }
.md-body :deep(tr:last-child td) { border-bottom: none; }
.md-body :deep(img) { max-width: 100%; border-radius: 8px; margin: 14px 0; }
.md-body :deep(hr) {
  margin: 30px 0; border: none; height: 1px;
  background: var(--border, rgba(128,128,128,.22));
}
.md-body :deep(a) { text-underline-offset: 3px; }

/* 本页目录：贴在正文上沿，字小一档，不抢戏 */
.toc { margin: 0 0 20px; padding: 10px 14px; font-size: 12.5px; }

@media (max-width: 780px) {
  .docs-side { position: static; max-height: none; }
  .docs-main { padding: 22px 18px 32px; }
  .md-body { font-size: 14.6px; }
}

</style>
