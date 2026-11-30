<template>
  <section class="settings-section">
    <div class="settings-section-heading"><h3>Emby 入库跟踪</h3></div>
    <SettingsItem label="逐集处理">
      <el-switch v-model="config.openListImportEnabled"/>
      <el-text size="small" type="info">当前集入库后开始下一集</el-text>
    </SettingsItem>
    <template v-if="config.openListImportEnabled">
      <SettingsItem label="Ani-RSS 的 STRM 目录">
        <el-input v-model.trim="config.openListStrmRoot" placeholder="/strm"/>
        <el-text size="small" type="info">将 MoviePilot 的 STRM 输出目录只读挂载到 Ani-RSS</el-text>
      </SettingsItem>
      <SettingsItem label="Emby 的 STRM 目录">
        <el-input v-model.trim="config.embyImportStrmRoot" placeholder="/media/strm"/>
        <el-text size="small" type="info">填写 Emby 容器内同一目录的位置</el-text>
      </SettingsItem>
      <SettingsItem label="Emby 地址">
        <el-input v-model.trim="config.embyImportHost" placeholder="http://emby:8096"/>
      </SettingsItem>
      <SettingsItem label="Emby API 密钥">
        <el-input v-model.trim="config.embyImportApiKey" show-password autocomplete="new-password"/>
      </SettingsItem>
      <SettingsItem label="动漫媒体库">
        <div class="import-settings-row">
          <el-select v-model="config.embyImportLibraryId" placeholder="读取后选择" style="min-width: 150px">
            <el-option v-for="library in libraryOptions" :key="library.id" :label="library.name" :value="library.id"/>
          </el-select>
          <el-button :loading="loading" @click="test">测试并读取媒体库</el-button>
        </div>
      </SettingsItem>
      <SettingsItem label="入库超时">
        <el-input-number v-model="config.openListImportTimeoutMinutes" :min="1" :precision="0">
          <template #suffix>分钟</template>
        </el-input-number>
      </SettingsItem>
      <SettingsItem label="Webhook 密钥（可选）">
        <div class="import-settings-row">
          <el-input v-model.trim="config.embyImportWebhookToken" show-password autocomplete="new-password"/>
          <el-button @click="generate">生成</el-button>
        </div>
        <el-input v-if="config.embyImportWebhookToken" :model-value="webhookUrl" readonly
                  aria-label="Emby Webhook 回调地址"/>
        <el-text size="small" type="info">在 Emby 中选择「新媒体已添加」。默认也会每分钟核对。</el-text>
      </SettingsItem>
    </template>
  </section>
</template>

<script setup>
import {computed, ref} from "vue";
import {ElMessage} from "element-plus";
import SettingsItem from "@/view/custom/SettingsItem.vue";
import {testOpenListImport} from "@/js/http.js";

const {config} = defineProps({config: {type: Object, required: true}})
const libraries = ref([])
const loading = ref(false)
const libraryOptions = computed(() => {
  const id = config.embyImportLibraryId
  return id && !libraries.value.some(library => library.id === id)
      ? [{id, name: id}, ...libraries.value] : libraries.value
})
const webhookUrl = computed(() => new URL(
    'api/openList/import/webhook?token=' + encodeURIComponent(config.embyImportWebhookToken),
    window.location.href).href)

async function test() {
  loading.value = true
  try {
    const {openListStrmRoot, embyImportHost, embyImportApiKey} = config
    const res = await testOpenListImport({openListStrmRoot, embyImportHost, embyImportApiKey})
    libraries.value = res.data
    if (libraries.value.length) ElMessage.success('STRM 目录可读取，已获取 Emby 媒体库')
    else ElMessage.warning('Emby 未返回媒体库，请检查服务端设置')
  } catch {
    // The API client shows the error message.
  } finally {
    loading.value = false
  }
}

function generate() {
  config.embyImportWebhookToken = Array.from(crypto.getRandomValues(new Uint8Array(24)),
      byte => byte.toString(16).padStart(2, '0')).join('')
}
</script>

<style scoped>
.import-settings-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  width: 100%;
}
.import-settings-row :deep(.el-input),
.import-settings-row :deep(.el-select) {
  flex: 1;
  width: auto;
}
</style>
