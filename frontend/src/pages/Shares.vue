<template>
  <div class="page" @contextmenu.prevent="ctx = { items: blankItems(), x: $event.clientX, y: $event.clientY }">
      <h2>我的分享</h2>
      <p class="muted sub">这里列出你创建过的所有分享链接</p>

      <!-- 骨架屏：数据没回来前先给「形状」，而不是白屏或"加载中…"字样。
           这样内容进来时是原地填满，不会出现"整块突然出现"的跳变。 -->
      <div v-if="loading" class="rows" aria-hidden="true">
        <div v-for="n in 3" :key="n" class="row card sk">
          <div class="row-main">
            <div class="sk-line w40"></div>
            <div class="sk-line w70 thin"></div>
          </div>
          <div class="row-ops">
            <div class="sk-btn"></div><div class="sk-btn"></div>
          </div>
        </div>
      </div>

      <div v-else-if="list.length === 0" class="empty">还没有分享，去文件列表点「分享」</div>

      <div v-else class="rows fade-in">
        <div v-for="s in list" :key="s.id" class="row card"
             @contextmenu.prevent.stop="ctx = { items: rowItems(s), x: $event.clientX, y: $event.clientY }">
          <div class="row-main">
            <div class="row-title">
              {{ s.nodeName || '（已删除）' }}
              <span class="row-kind">{{ s.nodeKind === 'dir' ? '文件夹' : '文件' }}</span>
            </div>
            <div class="row-link">/s/{{ s.id }}</div>
            <div class="row-meta muted">
              <span v-if="s.hasPassword">🔒 有提取码</span>
              <span v-else>公开</span>
              <span v-if="s.expiresAt">· 到期 {{ fmt(s.expiresAt) }}</span>
              <span v-else>· 永久</span>
              <span>· 下载 {{ s.downloadCount }} 次</span>
            </div>
          </div>
          <div class="row-ops">
            <button class="btn btn-sm" @click="copyLink(s)">复制</button>
            <button class="btn btn-sm" @click="showQr(s)">二维码</button>
            <button class="btn btn-sm btn-danger" @click="revoke(s)">取消分享</button>
          </div>
        </div>
      </div>

      <CtxMenu :menu="ctx" @close="ctx = null" />

      <!-- 二维码弹层：扫一下就能把链接带走，比复制粘贴给手机省一步 -->
      <div v-if="qrBox" class="mask" @click.self="qrBox = null">
        <div class="modal">
          <h3>{{ qrBox.title }}</h3>
          <div class="qr-body">
            <div class="qr-frame">
              <img v-if="qrBox.img" :src="qrBox.img" alt="分享二维码" />
              <div v-else class="qr-wait">生成中…</div>
            </div>
            <div class="qr-side">
              <div class="qr-line">
                <span class="qr-tag">分享页</span>
                <input class="input" :value="qrBox.page" readonly @focus="$event.target.select()" />
                <button class="btn btn-sm" @click="copy(qrBox.page)">复制</button>
              </div>
              <div v-if="qrBox.direct" class="qr-line">
                <span class="qr-tag">直链</span>
                <input class="input" :value="qrDirectLink" readonly @focus="$event.target.select()" />
                <button class="btn btn-sm" @click="copy(qrDirectLink)">复制</button>
              </div>
              <div v-if="qrBox.direct && qrBox.hasPassword" class="qr-pwd">
                <span class="qr-tag">提取码</span>
                <input class="input" v-model="qrBox.pwd" placeholder="填了才拼进直链" />
              </div>
              <p class="muted qr-hint">
                扫码打开分享页；直链可以原样粘进多线程下载器。<template v-if="qrBox.hasPassword">
                这条分享带提取码，填在上面的框里就会拼成能直接下载的地址 —— 代价是提取码跟着链接走了，只发给可信的人。</template>
              </p>
            </div>
          </div>
          <div class="modal-foot">
            <button class="btn" @click="qrBox = null">关闭</button>
          </div>
        </div>
      </div>

      <transition name="toast">
        <div v-if="toast" class="toast" :class="toast.kind">{{ toast.text }}</div>
      </transition>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { api } from '../api.js'
import CtxMenu from '../components/CtxMenu.vue'
import { qrDataUrl, directLink } from '../lib/qr.js'

const list = ref([])
const loading = ref(false)
const me = ref(null)
const ctx = ref(null)
/* 二维码弹层：{ title, page, direct, img, pwd, hasPassword }。
   打开时才现算，不预先批量生成 */
const qrBox = ref(null)

/**
 * 弹层里那条「能直接用的」直链。
 *
 * 库里只存提取码的哈希，拿不回明文，所以「我的分享」页默认只能给裸链接。
 * 让用户在弹层里自己填一次提取码，就地拼成可直接下载的地址 —— 这是唯一
 * 不把密码落库、又真的能用的做法。
 */
const qrDirectLink = computed(() => {
  const b = qrBox.value
  if (!b || !b.direct) return ''
  return b.pwd ? `${b.direct}?password=${encodeURIComponent(b.pwd)}` : b.direct
})

/* ---- 右键菜单条目 ----
   条目就是「这一行已有的按钮」换个入口：复制 / 取消分享。
   不发明新动作，右键和按钮永远做同一件事，用户不会疑惑。 */
function rowItems(s) {
  return [
    { label: '复制链接', run: () => copyLink(s) },
    { label: '复制直链', run: () => copyDirect(s), off: s.nodeKind === 'dir' },
    { label: '二维码', run: () => showQr(s) },
    { label: '打开分享页', run: () => window.open(`/s/${s.id}`, '_blank') },
    '-',
    { label: '取消分享', danger: true, run: () => revoke(s) },
  ]
}
function blankItems() {
  return [
    { label: '刷新', run: load },
    // 列表空的时候置灰：点上去什么都没发生，比没有这个条目更让人困惑
    { label: '全部复制', run: copyAll, off: !list.value.length },
  ]
}

async function copyAll() {
  if (!list.value.length) return
  const text = list.value.map(s => `${location.origin}/s/${s.id}`).join('\n')
  await navigator.clipboard.writeText(text)
  showToast(`已复制 ${list.value.length} 条链接`)
}

function fmt(iso) {
  return new Date(iso).toLocaleString('zh-CN')
}

async function load() {
  loading.value = true
  try { list.value = await api.myShares() } catch (e) {} finally { loading.value = false }
}

async function loadMe() {
  try { me.value = await api.me() } catch (e) {}
}

function copy(txt) {
  if (!txt) return
  navigator.clipboard.writeText(txt).then(() => showToast('已复制'))
}

function copyLink(s) {
  navigator.clipboard.writeText(`${location.origin}/s/${s.id}`).then(() => showToast('已复制'))
}

/**
 * 复制直链（可以直接粘进多线程下载器）。
 *
 * 这里拿不到提取码明文（库里只存哈希），所以带密码的分享只能复制出裸链接，
 * 提示用户自己补 `?password=提取码` —— 比悄悄给一条用不了的链接诚实。
 */
function copyDirect(s) {
  const d = directLink(s, s.nodeKind, '')
  if (!d) {
    showToast('文件夹没有直链，对方打开分享页后自己挑', 'err')
    return
  }
  navigator.clipboard.writeText(d).then(() =>
    showToast(s.hasPassword ? '已复制直链，还需在末尾补 ?password=提取码' : '已复制直链'))
}

/** 打开二维码弹层。二维码只编码分享页 —— 扫码的人先看到「这是什么」再决定下不下。 */
async function showQr(s) {
  const page = `${location.origin}/s/${s.id}`
  qrBox.value = {
    title: s.nodeName || s.id,
    page,
    direct: directLink(s, s.nodeKind, ''),
    hasPassword: !!s.hasPassword,
    pwd: '',
    img: '',
  }
  try { qrBox.value.img = await qrDataUrl(page) } catch (e) { /* 生成失败就让图片留空，链接还能手动复制 */ }
}

async function revoke(s) {
  if (!confirm('取消这条分享？对方将无法再访问')) return
  try { await api.revokeShare(s.id); await load(); showToast('已取消分享') } catch (e) { showToast(e.message, 'err') }
}

/* 轻提示。这个页面原来用原生 alert / confirm（阻塞线程），
   顺手换掉 alert 部分；confirm 保留——它只在「取消分享」一处用，
   引入整套确认框组件不值得，等下一次要改这个页面时一起换。 */
const toast = ref(null)
let toastTimer = null
function showToast(text, kind = 'info') {
  toast.value = { text, kind }
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => (toast.value = null), 2600)
}

onMounted(() => {
  // 并行拉取：侧栏配额和列表互不依赖，串行会让骨架屏多停一会儿
  load()
  loadMe()
})
</script>

<style scoped>
/* 布局骨架（.shell/.side/.main）已经搬到 AppShell 里，
   这里只留「内容区」自己的样式，避免三份重复定义互相打架。 */
.page { padding: 30px var(--page-pad) 46px; }
/* toast：和 Home 同款，抄过来而不是抽全局 —— 只有这一个页面需要时先就近放，
   第三处需要时再统一到全局样式表。 */
.toast {
  position: fixed; left: 50%; bottom: 40px; transform: translateX(-50%);
  z-index: 2000; padding: 10px 18px; border-radius: 9px; font-size: 14px;
  background: #2b3144; color: #fff; box-shadow: 0 10px 28px rgba(16, 20, 40, .26);
  max-width: 420px; text-align: center; pointer-events: none;
}
.toast.err { background: #c0392b; }
.toast.ok { background: #1f8a55; }
.toast-enter-active, .toast-leave-active { transition: opacity .18s, transform .18s; }
.toast-enter-from, .toast-leave-to { opacity: 0; transform: translateX(-50%) translateY(8px); }
/* 内容宽度上限由全局 styles/page-layout.css 统一给（随侧栏收放自适应） */
.page h2 { margin: 0 0 6px; font-size: 21px; }
.sub { margin: 5px 0 22px; font-size: 13.5px; }

.rows { display: flex; flex-direction: column; gap: 10px; }
.row { display: flex; align-items: center; gap: 14px; padding: 14px 18px; }
.row-main { flex: 1; min-width: 0; }
.row-link { font-size: 14px; font-weight: 600; font-family: ui-monospace, monospace; }
.row-meta { font-size: 12.5px; margin-top: 6px; display: flex; gap: 6px; flex-wrap: wrap; }
.row-title { font-size: 14.5px; font-weight: 600; display: flex; align-items: center; gap: 8px; }
/* 「文件 / 文件夹」小标签：目录没有直链、二维码只编码分享页，
   这些差异都建立在这一眼可辨的类型上，所以标出来而不是靠用户猜 */
.row-kind {
  font-size: 11.5px; font-weight: 500; color: var(--ink-2, #6b7280);
  border: 1px solid var(--line, #e5e7eb); border-radius: 4px; padding: 1px 6px;
}
.row-ops { display: flex; gap: 6px; }

/* ---- 二维码弹层 ----
   和 Home.vue 的弹窗同观感（遮罩 + 居中卡片）。两个页面各自 scoped 一份，
   没有抽成全局组件：样式不到 40 行，抽出去反而多一层间接。 */
.mask {
  position: fixed; inset: 0; z-index: 1500; background: rgba(16, 20, 32, .42);
  display: flex; align-items: center; justify-content: center; padding: 24px;
}
.modal {
  width: 600px; max-width: 100%; max-height: 88vh; overflow: auto;
  background: #fff; border-radius: 14px; padding: 22px 24px 18px;
  box-shadow: 0 24px 64px rgba(16, 20, 40, .28);
}
.modal h3 { margin: 0 0 16px; font-size: 17px; font-weight: 650; word-break: break-all; }
.qr-body { display: flex; gap: 18px; align-items: flex-start; }
.qr-frame {
  width: 168px; height: 168px; flex-shrink: 0; padding: 6px;
  border: 1px solid var(--line, #e5e7eb); border-radius: 10px; background: #fff;
  display: flex; align-items: center; justify-content: center;
}
.qr-frame img { width: 100%; height: 100%; display: block; }
/* 二维码还没生成出来时占住同样大小的框，弹窗不会先矮后高抖一下 */
.qr-wait { font-size: 12.5px; color: var(--ink-2, #6b7280); }
.qr-side { flex: 1; min-width: 0; }
.qr-line { display: flex; gap: 6px; align-items: center; }
.qr-line + .qr-line { margin-top: 8px; }
/* 提取码行和链接行同形，只是输入框可编辑 —— 视觉上仍然是「一行标签 + 一个框」 */
.qr-pwd { display: flex; gap: 6px; align-items: center; margin-top: 8px; }
.qr-tag { flex: 0 0 42px; font-size: 12.5px; color: var(--ink-2, #6b7280); }
.qr-hint { font-size: 12.5px; margin: 10px 0 0; line-height: 1.6; }
.modal-foot { display: flex; justify-content: flex-end; gap: 8px; margin-top: 18px; }

/* ---- 骨架屏 ----
   用和真实行完全相同的盒模型（同样的 padding / gap / 高度），
   数据回来后是"原地填满"，不会因为尺寸变化抖一下。 */
.sk { pointer-events: none; }
.sk-line, .sk-btn {
  background: linear-gradient(90deg, #eef1f7 25%, #f6f8fc 37%, #eef1f7 63%);
  background-size: 400% 100%;
  animation: sk-shimmer 1.4s ease-in-out infinite;
  border-radius: 5px;
}
.sk-line { height: 12px; }
.sk-line.w40 { width: 40%; }
.sk-line.w70 { width: 70%; }
.sk-line.thin { height: 9px; margin-top: 9px; }
.sk-btn { width: 56px; height: 28px; border-radius: 7px; flex-shrink: 0; }
@keyframes sk-shimmer {
  0%   { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}

/* 数据就位后整组轻轻淡入，取代"突然出现" */
.fade-in { animation: content-in .26s cubic-bezier(.25,.55,.4,.95) both; }
@keyframes content-in {
  from { opacity: .55; transform: translateY(4px); }
  to   { opacity: 1;   transform: none; }
}

@media (prefers-reduced-motion: reduce) {
  .sk-line, .sk-btn { animation: none; }
  .fade-in { animation: none; }
}
</style>
