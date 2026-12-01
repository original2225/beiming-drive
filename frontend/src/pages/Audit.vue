<template>
  <div class="page">
    <h2>操作记录</h2>
    <p class="muted sub">
      最近 30 天里谁动了云盘。移动、删除、改名只有管理员能做；
      普通用户的上传、建目录、复制都会记在这里，可以撤回。
    </p>

    <div class="bar">
      <label class="sel">
        范围
        <select v-model.number="days" @change="load">
          <option :value="1">今天</option>
          <option :value="7">7 天</option>
          <option :value="30">30 天</option>
        </select>
      </label>
      <button class="btn" :disabled="loading" @click="load">{{ loading ? '刷新中…' : '刷新' }}</button>
    </div>

    <p v-if="err" class="err">{{ err }}</p>
    <p v-else-if="!loading && !rows.length" class="muted empty">这段时间没有任何操作</p>

    <div v-else class="list">
      <div class="head">
        <span>时间</span><span>谁</span><span>做了什么</span><span>对象</span><span class="r">操作</span>
      </div>
      <div v-for="r in rows" :key="r.id" class="row" :class="{ undone: r.undone_at }">
        <span class="t">{{ fmt(r.created_at) }}</span>
        <span class="who">{{ r.user_name || r.user_email || '—' }}</span>
        <span class="act">{{ label(r.action) }}</span>
        <span class="obj">{{ obj(r) }}</span>
        <span class="r">
          <button v-if="canUndo(r)" class="btn undo" :disabled="busy === r.id" @click="undo(r)">
            {{ busy === r.id ? '撤回中…' : '撤回' }}
          </button>
          <span v-else-if="r.undone_at" class="tag">已撤回</span>
          <span v-else class="tag muted">—</span>
        </span>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted } from 'vue'
import * as api from '../api.js'

const days = ref(30)
const rows = ref([])
const loading = ref(false)
const busy = ref(0)
const err = ref('')

const LABELS = {
  'file.upload': '上传',
  'file.mkdir': '新建文件夹',
  'file.rename': '重命名',
  'file.move': '移动',
  'file.trash': '移入回收站',
  'file.purge': '彻底删除',
  'file.copy': '复制',
  'file.visibility': '改公开状态',
  'share.create': '创建分享',
}

function label(a) { return LABELS[a] || a }
function canUndo(r) {
  return !r.undone_at && ['file.upload', 'file.mkdir', 'file.rename', 'file.move', 'file.trash', 'file.copy'].includes(r.action)
}
function parseDetail(r) {
  if (!r.detail) return {}
  try { return typeof r.detail === 'string' ? JSON.parse(r.detail) : r.detail } catch (e) { return {} }
}
function obj(r) {
  const d = parseDetail(r)
  return d.name || d.afterName || (d.nodeId ? '#' + d.nodeId : (r.target || '—'))
}
function fmt(s) {
  if (!s) return '—'
  const d = new Date(s)
  const p = (n) => String(n).padStart(2, '0')
  return `${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

async function load() {
  loading.value = true; err.value = ''
  try {
    const d = await api.auditList(days.value)
    rows.value = Array.isArray(d) ? d : (d.items || [])
  } catch (e) {
    err.value = e.message || '读不到操作记录'
  } finally {
    loading.value = false
  }
}

async function undo(r) {
  busy.value = r.id
  try {
    await api.auditUndo(r.id)
    await load()
  } catch (e) {
    err.value = e.message || '撤回失败'
  } finally {
    busy.value = 0
  }
}

onMounted(load)
</script>

<style scoped>
.page { padding: 4px 2px 40px; }
.sub { margin: -6px 0 16px; font-size: 13px; }
.bar { display: flex; align-items: center; gap: 10px; margin-bottom: 14px; }
.sel { font-size: 13px; color: #6b7385; display: flex; align-items: center; gap: 6px; }
.sel select {
  font: inherit; font-size: 13px; padding: 5px 8px; border-radius: 8px;
  border: 1px solid var(--border, #e3e6ef); background: #fff; color: #333;
}
.btn {
  font: inherit; font-size: 13px; padding: 6px 14px; border-radius: 8px; cursor: pointer;
  border: 1px solid var(--border, #e3e6ef); background: #fff; color: #3d4658;
  transition: background .15s ease, border-color .15s ease;
}
.btn:hover { background: #f5f6fb; }
.btn:disabled { opacity: .55; cursor: default; }
.err { color: #cf4f4f; font-size: 13px; }
.empty { font-size: 13px; padding: 28px 4px; }
.list { border: 1px solid var(--border, #eceef4); border-radius: 12px; overflow: hidden; background: #fff; }
.head, .row {
  display: grid; grid-template-columns: 110px 130px 96px 1fr 88px;
  gap: 12px; align-items: center; padding: 10px 14px; font-size: 13px;
}
.head { background: #fafbfe; color: #8b93a3; font-size: 12px; border-bottom: 1px solid #eceef4; }
.row { border-bottom: 1px solid #f2f4f9; }
.row:last-child { border-bottom: 0; }
.row.undone { color: #a3aab8; }
.row.undone .act { text-decoration: line-through; }
.t { color: #7b8494; font-variant-numeric: tabular-nums; }
.who { color: #3d4658; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.act { color: #4b5464; }
.obj { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: #2f3746; }
.r { text-align: right; }
.undo { color: #b4453f; border-color: #f0d7d5; }
.undo:hover { background: #fdf3f2; }
.tag { font-size: 12px; color: #98a0b0; }
</style>
