<template>
  <el-dialog v-model="visible" :title="ani.title + ' · 分集管理'" width="min(700px, 94vw)">
    <div class="episode-toolbar">
      <el-text v-if="view.rows.length" size="small" type="info">
        {{ imported }} / {{ view.rows.length }} 集 STRM 已生成
      </el-text>
      <el-button v-if="view.enabled" icon="Refresh" :loading="checking" @click="check()">
        重新检查
      </el-button>
      <el-button v-else-if="error" icon="Refresh" @click="load">刷新</el-button>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon/>
    <el-alert v-else-if="loaded && !view.enabled"
              title="在设置 → 下载 → STRM 自动生成中启用订阅队列"
              type="info" :closable="false" show-icon/>
    <div v-loading="!loaded" class="episode-content">
      <el-empty v-if="loaded && !error && !view.rows.length"
                description="暂无分集记录，可重新检查订阅资源"/>
      <div v-for="(row, index) in view.rows" :key="row.name + ':' + index" class="episode-row">
        <div class="episode-info">
          <strong>{{ row.name }}</strong>
          <el-text v-if="row.detail" size="small"
                   :type="row.overdue || row.status === 'FAILED' || row.history === 'exhausted' || row.history === 'unsupported' ? 'danger' : 'info'">
            {{ row.detail }}
          </el-text>
          <el-text v-if="row.strm" size="small" type="info" class="strm-path">{{ row.strm }}</el-text>
          <el-progress v-if="row.status === 'DOWNLOADING' && row.progress != null" :percentage="row.progress"/>
        </div>
        <div class="episode-actions">
          <el-tag effect="light" :type="row.overdue ? 'warning' : states[row.status]?.type">
            {{ states[row.status]?.label ?? row.status }}
          </el-tag>
          <el-text v-if="row.overdue" type="warning" size="small">等待超时</el-text>
          <el-button v-if="view.enabled && row.episode > 0 && ani.enable && (row.status === 'FAILED' || row.history === 'exhausted')"
                     type="primary" size="small" :loading="checking" @click="check(row.episode)">
            {{ row.status === 'FAILED' ? '重试本集' : '重试登记' }}
          </el-button>
        </div>
      </div>
    </div>
  </el-dialog>
</template>

<script setup>
import {computed, onUnmounted, ref, watch} from "vue";
import {checkOpenListEpisodes, openListEpisodes} from "@/js/http.js";

const states = {
  QUEUED: {label: '排队中', type: 'info'},
  DOWNLOADING: {label: '下载与归档中', type: 'primary'},
  ARCHIVED: {label: '云盘已归档', type: 'info'},
  GENERATING: {label: '生成 STRM 中', type: 'primary'},
  STRM_READY: {label: 'STRM 已生成', type: 'success'},
  VERIFYING: {label: '等待核对', type: 'warning'},
  IMPORTED: {label: 'STRM 已生成', type: 'success'},
  FAILED: {label: '处理失败', type: 'danger'}
}
const visible = ref(false)
const ani = ref({})
const view = ref({enabled: false, rows: []})
const loaded = ref(false)
const checking = ref(false)
const error = ref('')
const imported = computed(() => view.value.rows.filter(row => ['STRM_READY', 'IMPORTED'].includes(row.status)).length)

let timer
let request = 0

async function load() {
  clearTimeout(timer)
  const seq = ++request
  try {
    const response = await openListEpisodes(ani.value.id)
    if (seq === request) {
      view.value = response.data
      error.value = ''
    }
  } catch (e) {
    if (seq === request) error.value = e.message || '无法读取分集状态'
  } finally {
    if (seq === request && visible.value) {
      loaded.value = true
      timer = setTimeout(load, 4000)
    }
  }
}

async function check(episode) {
  const id = ani.value.id
  checking.value = true
  try {
    await checkOpenListEpisodes(id, episode)
    if (visible.value && id === ani.value.id) await load()
  } catch {
    // The API client shows the error message.
  } finally {
    if (id === ani.value.id) checking.value = false
  }
}

function show(subscription) {
  ani.value = subscription
  view.value = {enabled: false, rows: []}
  loaded.value = false
  checking.value = false
  error.value = ''
  visible.value = true
  load()
}

function stop() {
  clearTimeout(timer)
  request++
}

watch(visible, value => { if (!value) stop() })
onUnmounted(stop)
defineExpose({show})
</script>

<style scoped>
.episode-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 10px;
}
.episode-content {
  min-height: 120px;
  max-height: 60dvh;
  overflow-y: auto;
}
.episode-row {
  padding: 13px 0;
  border-bottom: 1px solid var(--el-border-color-lighter);
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 14px;
}
.episode-info,
.episode-actions {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.episode-info {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}
.episode-actions {
  align-items: flex-end;
  flex-shrink: 0;
}
.strm-path {
  overflow-wrap: anywhere;
}
</style>
