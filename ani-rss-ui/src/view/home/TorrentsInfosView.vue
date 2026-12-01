<template>
  <div class="torrents-page app-page-layout">
    <PageHeaderView title="下载" :subtitle="`共 ${torrentsInfos.length} 个任务`"/>
    <div class="torrents-body app-page-content app-page-padding">
      <div class="torrents-container">
        <div class="torrents-toolbar">
          <el-tabs v-model="activeTab" class="torrents-tabs">
            <el-tab-pane name="downloading">
              <template #label>
                <span class="tab-label">下载中</span>
                <el-tag size="small" type="primary">{{ downloadingInfos.length }}</el-tag>
              </template>
            </el-tab-pane>
            <el-tab-pane name="completed">
              <template #label>
                <span class="tab-label">已完成</span>
                <el-tag size="small" type="success">{{ completedInfos.length }}</el-tag>
              </template>
            </el-tab-pane>
            <el-tab-pane name="failed">
              <template #label>
                <span class="tab-label">失败</span>
                <el-tag size="small" type="danger">{{ failedInfos.length }}</el-tag>
              </template>
            </el-tab-pane>
          </el-tabs>
          <div class="sort-actions">
            <el-button v-if="activeTab === 'failed'" type="danger" plain
                       :disabled="!failedInfos.length || deleting" :loading="deleting"
                       @click="clearFailedTasks">清理失败任务</el-button>
            <el-dropdown trigger="click" @command="changeSortType">
              <el-button class="sort-field-button">
                <el-icon>
                  <Sort/>
                </el-icon>
                <span>{{ currentSortLabel }}</span>
                <el-icon class="sort-field-arrow">
                  <ArrowDown/>
                </el-icon>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item
                      v-for="item in sortTypeList"
                      :key="item.value"
                      :command="item.value">
                    <span class="sort-option-label">{{ item.label }}</span>
                    <el-icon v-if="sortType === item.value" class="el-icon--right">
                      <Check/>
                    </el-icon>
                  </el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <el-tooltip :content="sortOrder === 'asc' ? '正序' : '倒序'" placement="top">
              <el-button
                  :aria-label="sortOrder === 'asc' ? '正序' : '倒序'"
                  class="sort-order-button"
                  @click="toggleSortOrder">
                <el-icon>
                  <SortUp v-if="sortOrder === 'asc'"/>
                  <SortDown v-else/>
                </el-icon>
              </el-button>
            </el-tooltip>
          </div>
        </div>
        <el-empty v-if="!activeTorrentsInfos.length" :description="emptyDescription" class="torrents-empty"/>
        <el-scrollbar v-else class="torrents-scrollbar">
          <el-card v-for="torrentsInfo in activeTorrentsInfos"
                   :key="torrentsInfo.hash || torrentsInfo.id || torrentsInfo.name"
                   shadow="never"
                   class="torrents-card">
            <p>{{ torrentsInfo.name }}</p>
            <el-progress :percentage="torrentsInfo['progress']"/>
            <div class="torrents-size-info">
              {{ formatTorrentSize(torrentsInfo['completed']) + ' / ' + formatTorrentSize(torrentsInfo['size']) }}
            </div>
            <div class="flex torrents-footer">
              <div class="torrents-tags">
                <el-tag v-for="tag in torrentsInfo['tagList']" type="info">
                  {{ torrentsInfo.openList && tag === '下载完成' ? '云盘已归档' : tag }}
                </el-tag>
              </div>
              <div>
                <el-tag type="primary">
                  {{ downloadStatus(torrentsInfo) }}
                </el-tag>
                <el-button class="delete-task-button" type="danger" plain size="small"
                           :disabled="deleting" @click="deleteTask(torrentsInfo)">删除任务</el-button>
              </div>
            </div>
            <el-text v-if="torrentsInfo.episodeImportDetail" type="info" size="small">
              {{ torrentsInfo.episodeImportDetail }}
            </el-text>
          </el-card>
        </el-scrollbar>
      </div>
    </div>
  </div>
</template>

<script setup>
import {computed, onActivated, onDeactivated, onUnmounted, ref} from "vue";
import * as http from "@/js/http.js";
import {ArrowDown, Check, Sort, SortDown, SortUp} from "@element-plus/icons-vue";
import {formatSize} from "@/js/format.js";
import PageHeaderView from "@/view/custom/PageHeaderView.vue";
import {ElMessage, ElMessageBox} from "element-plus";

const activeTab = ref('downloading')
// 记录排序方式
let sortType = ref('name')
// 记录排序顺序 asc=正序, desc=倒序
let sortOrder = ref('asc')

let sortTypeList = [
  {
    label: "名称",
    value: "name",
    fun: (value) => {
      return value.sort((a, b) => a.name.localeCompare(b.name));
    }
  },
  {
    label: "开始时间",
    value: "startTime",
    fun: (value) => value.sort((a, b) => {
      const aTime = Number(a.startTime) || 0
      const bTime = Number(b.startTime) || 0
      if (!aTime && !bTime) return 0
      if (!aTime) return 1
      if (!bTime) return -1
      return aTime - bTime
    })
  },
  {
    label: "进度",
    value: "progress",
    fun: (value) => {
      return value.sort((a, b) => b.progress - a.progress);
    }
  }
]

let polling = false
let stopped = false

let torrentsInfos = ref([])
const deleting = ref(false)
let listRequest = 0

const completedInfos = computed(() => torrentsInfos.value.filter(isCompleted))
const isFailed = item => item.state === 'error' || item.episodeImportStatus === 'FAILED'
const failedInfos = computed(() => torrentsInfos.value.filter(isFailed))
const downloadingInfos = computed(() => torrentsInfos.value.filter(item => !isCompleted(item) && !isFailed(item)))
const activeTorrentsInfos = computed(() => activeTab.value === 'completed' ? completedInfos.value
    : activeTab.value === 'failed' ? failedInfos.value : downloadingInfos.value)
const emptyDescription = computed(() => activeTab.value === 'completed' ? '当前无已完成任务'
    : activeTab.value === 'failed' ? '当前无失败任务' : '当前无下载中任务')
const currentSortLabel = computed(() => sortTypeList.find(item => item.value === sortType.value)?.label || '名称')

const isCompleted = item => {
  if (item.openList && item.episodeImportStatus) return ['STRM_READY', 'IMPORTED'].includes(item.episodeImportStatus)
  return item.state === 'stoppedUP'
}

const downloadStatus = item => {
  if (!item.openList) return item.state
  if (['IMPORTED', 'STRM_READY'].includes(item.episodeImportStatus)) return 'STRM 已生成'
  if (item.episodeImportStatus === 'FAILED') return '处理失败'
  if (item.episodeImportStatus === 'GENERATING') return '生成 STRM 中'
  if (item.episodeImportStatus === 'ARCHIVED') return '云盘已归档 · 等待 STRM'
  if (!isCompleted(item)) return item.state
  return '云盘已归档'
}

const formatTorrentSize = bytes => {
  const size = Number(bytes)
  if (!Number.isFinite(size) || size < 0) {
    return '-'
  }
  return size === 0 ? '0 B' : formatSize(size)
}

const resort = () => {
  torrentsInfos.value = sortInfos(torrentsInfos.value)
}

let changeSortType = type => {
  if (sortType.value === type) {
    return
  }
  sortType.value = type
  sortOrder.value = 'asc'
  resort()
}

let toggleSortOrder = () => {
  sortOrder.value = sortOrder.value === 'asc' ? 'desc' : 'asc'
  resort()
}

let sortInfos = (infos) => {
  for (let sortTypeItem of sortTypeList) {
    let {value, fun} = sortTypeItem;
    if (value !== sortType.value) {
      continue
    }
    let sorted = fun([...infos])
    if (sortOrder.value === 'asc') return sorted
    // Keep tasks with unknown start time at the end in both directions.
    if (sortType.value === 'startTime') {
      return sorted.filter(item => Number(item.startTime) > 0).reverse()
          .concat(sorted.filter(item => !(Number(item.startTime) > 0)))
    }
    return sorted.reverse()
  }
  return infos;
}

const loadTasks = async () => {
  const request = ++listRequest
  const res = await http.torrentsInfos()
  if (request === listRequest) {
    torrentsInfos.value = sortInfos(res.data)
  }
}

const removeTasks = async (ids, failedOnly, message) => {
  if (deleting.value) return
  deleting.value = true
  try {
    await ElMessageBox.confirm(message, '删除下载任务', {
      type: 'warning', confirmButtonText: '删除任务', cancelButtonText: '取消'
    })
    const res = await http.deleteDownloadTasks(ids, failedOnly)
    ++listRequest // Ignore a poll response started before deletion completed.
    const {deleted, failed} = res.data
    torrentsInfos.value = torrentsInfos.value.filter(item => !deleted.includes(taskKey(item)))
    if (failed.length) {
      ElMessage.warning(`已清理 ${deleted.length} 个任务，${failed.length} 个任务未删除，请刷新后重试`)
    } else {
      ElMessage.success(`已删除 ${deleted.length} 个任务，已下载文件保留`)
    }
    await loadTasks()
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      // API errors are displayed by the shared HTTP client.
      console.warn('删除下载任务未完成', error)
    }
  } finally {
    deleting.value = false
  }
}

const taskKey = item => item.id || item.hash

const deleteTask = item => removeTasks([taskKey(item)], false,
    `删除任务“${item.name}”？正在运行的任务会停止，已下载文件和暂存文件保留。`)

const clearFailedTasks = () => removeTasks(failedInfos.value.map(taskKey), true,
    `清理当前 ${failedInfos.value.length} 个失败任务？已下载文件和暂存文件保留；已恢复下载的任务会跳过。`)

let startPolling = async () => {
  if (polling) {
    return
  }
  polling = true
  while (!stopped) {
    try {
      await loadTasks()
    } catch (_) {
    }
    await sleep(3000)
  }
  polling = false
}

let sleep = ms => {
  return new Promise(resolve => setTimeout(resolve, ms));
}

const resumePolling = () => {
  stopped = false
  startPolling()
}

const pausePolling = () => {
  stopped = true
}

onActivated(resumePolling)
onDeactivated(pausePolling)
onUnmounted(pausePolling)
</script>

<style scoped>
.torrents-container {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.torrents-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 4px 10px;
  flex-shrink: 0;
}

.torrents-tabs {
  flex: 1;
  min-width: 0;
}

.torrents-tabs :deep(.el-tabs__header) {
  margin: 0;
}

.torrents-tabs :deep(.el-tabs__nav-wrap:after) {
  height: 0;
}

.torrents-tabs :deep(.el-tabs__item) {
  height: 36px;
  font-weight: 600;
}

.tab-label {
  margin-right: 6px;
  flex-shrink: 0;
}

.sort-actions {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 4px;
}

.sort-actions .el-button {
  margin-left: 0;
}

.sort-field-button {
  min-width: 82px;
  padding: 0 9px;
}

.sort-field-arrow {
  margin-left: 6px;
  color: var(--el-text-color-placeholder);
  font-size: 12px;
}

.sort-order-button {
  width: 30px;
  height: 30px;
  padding: 0;
}

.torrents-scrollbar {
  flex: 1;
  overflow: hidden;
}

.torrents-empty {
  flex: 1;
}

.torrents-card {
  margin-bottom: 4px;
}

.torrents-size-info {
  font-size: 13px;
  line-height: 20px;
  font-variant-numeric: tabular-nums;
  color: var(--el-text-color-regular);
}

.torrents-footer {
  margin-top: 4px;
  width: 100%;
  justify-content: space-between;
}

.delete-task-button {
  margin-left: 8px;
}

.torrents-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}

@media (max-width: 700px) {
  .torrents-tabs {
    flex: 1 0 100%;
  }

  .sort-actions {
    margin-left: auto;
  }

  .torrents-toolbar {
    flex-wrap: wrap;
    align-items: flex-end;
    gap: 6px;
    padding: 0 0 8px;
  }

  .torrents-tabs :deep(.el-tabs__item) {
    padding: 0 10px;
  }
}
</style>
