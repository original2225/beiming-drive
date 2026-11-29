<template>
  <div v-if="menu" ref="el" class="ctx-menu" :style="style" @click.stop>
    <template v-for="(it, i) in menu.items" :key="i">
      <div v-if="it === '-'" class="ctx-sep"></div>
      <div v-else class="ctx-item" :class="{ danger: it.danger, off: it.off }"
           @click="pick(it)">{{ it.label }}</div>
    </template>
  </div>
</template>

<script setup>
/* 通用右键菜单组件。
 *
 * 为什么抽出来：Home.vue 里的右键菜单写得很顺（它只有一个页面要管），
 * 但 Shares / Downloader / Storage / AdminUsers 各有各的「能做的事」，
 * 而右键这件事的骨架——定位、翻转、点外关闭、Esc、点条目后自动关——
 * 每页都一模一样。让四个页面各抄一份，将来改一个细节（比如加键盘导航）
 * 要改五处。所以骨架收进这个组件，各页面只负责「给哪些条目」。
 *
 * 用法（页面里）：
 *   <CtxMenu :menu="ctx" @pick="fn" @close="ctx = null" />
 *   onMounted 里 useCtxHoster(ctxHost)：把 @contextmenu 接到容器上，
 *   openCtx(ev, items) 记录坐标并弹菜单。
 */
import { ref, computed, watch, onMounted, onBeforeUnmount, nextTick } from 'vue'

const props = defineProps({
  /// { items: [ {label, run, danger} | '-' ], x, y }
  /// 条目里的 run 是页面自己的函数；组件不关心它做什么，只负责在点击时调它。
  menu: { type: Object, default: null },
})
const emit = defineEmits(['close'])

const el = ref(null)
const style = ref({})

// 定位：先按鼠标点摆出去，等 DOM 出来量到真实尺寸再决定要不要翻转。
// 两步走是因为组件渲染前量不到自己的宽高。
watch(() => props.menu, async (m) => {
  if (!m) return
  style.value = { left: m.x + 'px', top: m.y + 'px' }
  await nextTick()
  const box = el.value
  if (!box) return
  const r = box.getBoundingClientRect()
  let x = m.x, y = m.y
  if (x + r.width > window.innerWidth - 8) x = Math.max(8, m.x - r.width)
  if (y + r.height > window.innerHeight - 8) y = Math.max(8, m.y - r.height)
  style.value = { left: x + 'px', top: y + 'px' }
})

function pick(it) {
  // 置灰项点了没反应，也不关菜单 —— 关掉会让人以为「点成功了但什么都没发生」。
  if (it.off) return
  emit('close')
  // 先关再执行：动作里如果有二次确认弹窗，菜单还开着会挡住
  it.run && it.run()
}

/* ---- 点外关闭 + Esc 关闭 ----
   contextmenu 的 document 监听必须用 capture（知识库那卡的老教训）：
   冒泡阶段监听会在目标元素的 handler 之后跑，把刚打开的菜单立刻关掉。
   也就是「右键某行，弹出来的是空白处的菜单」。 */
function closeOnCtx(e) {
  if (!props.menu) return
  if (e.target.closest && e.target.closest('.ctx-menu')) return
  emit('close')
}
function closeOnEsc(e) { if (e.key === 'Escape') emit('close') }

onMounted(() => {
  document.addEventListener('contextmenu', closeOnCtx, true)
  document.addEventListener('click', closeOnCtx, true)
  document.addEventListener('keydown', closeOnEsc)
})
onBeforeUnmount(() => {
  document.removeEventListener('contextmenu', closeOnCtx, true)
  document.removeEventListener('click', closeOnCtx, true)
  document.removeEventListener('keydown', closeOnEsc)
})
</script>

<style scoped>
.ctx-menu {
  position: fixed; z-index: 900;
  /* 宽度按内容走，不写死：两点菜单不至于宽成一根横条，长条目也不会被截断。
     160px 是「一行 4 字中文（56px）+ 左右内缩 24 + 菜单内边距 10」的舒适下限。
     两项菜单落成 160×84 ≈ 1.9:1，比 2.1:1 更接近方正的观感，
     又没窄到让「全部复制」贴边 —— 严格 1.618 需要 136px，中文四字会挤。 */
  width: max-content; min-width: 160px; max-width: min(300px, calc(100vw - 24px));
  background: #fff; border: 1px solid var(--line); border-radius: 10px;
  box-shadow: 0 12px 32px rgba(20, 26, 48, .16), 0 2px 6px rgba(20, 26, 48, .06);
  padding: 5px; font-size: 14px; user-select: none;
  animation: ctx-in .09s ease-out;
}
@keyframes ctx-in {
  from { opacity: 0; transform: scale(.96) translateY(-2px); }
  to   { opacity: 1; transform: none; }
}
.ctx-item {
  padding: 8px 12px; border-radius: 7px; cursor: pointer;
  display: flex; align-items: center; gap: 6px;
}
.ctx-item:hover { background: #f2f4fb; }
.ctx-item.danger { color: var(--danger); }
.ctx-item.danger:hover { background: #fff5f4; }
/* 置灰项：看得见但不能点。用在「空列表时的全部复制」这种地方 —— 
   藏起来会让菜单条数忽多忽少，留着置灰位置稳定。 */
.ctx-item.off { opacity: .38; cursor: default; }
.ctx-item.off:hover { background: transparent; }
.ctx-sep { height: 1px; background: var(--line); margin: 4px 2px; }
</style>
