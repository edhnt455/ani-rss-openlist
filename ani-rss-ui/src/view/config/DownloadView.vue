<template>
  <div
      class="download-settings-form full-width">
    <section class="settings-section">
      <div class="settings-section-heading">
        <h3>下载器连接</h3>
      </div>
      <SettingsItem label="下载工具">
        <el-select v-model:model-value="props.config.downloadToolType">
          <el-option label="qBittorrent" value="qBittorrent"/>
          <el-option label="Transmission" value="Transmission"/>
          <el-option label="Aria2" value="Aria2"/>
          <el-option v-for="tool in pluginTools" :key="tool" :label="tool + '（插件）'" :value="tool"/>
          <el-option label="OpenList" value="OpenList"/>
        </el-select>
      </SettingsItem>
      <SettingsItem label="地址">
        <el-input
            v-model.trim="props.config.downloadToolHost"
            placeholder="http://192.168.1.x:8080"
            autocomplete="new-password"/>
      </SettingsItem>
      <SettingsItem v-if="props.config.downloadToolType === 'qBittorrent'" label="ApiKey">
        <el-input
            v-model.trim="props.config.downloadToolPassword"
            placeholder="qbt_xxxx"
            show-password
            autocomplete="new-password">
          <template #prefix>
            <el-icon class="el-input__icon">
              <Key/>
            </el-icon>
          </template>
        </el-input>
        <div v-if="!props.config.downloadToolPassword.startsWith('qbt_')" class="full-width margin-top-4">
          <el-alert show-icon type="warning" :closable="false">
            <template #title>
              ApiKey 未正确配置
            </template>
          </el-alert>
        </div>
      </SettingsItem>
      <SettingsItem v-else-if="props.config.downloadToolType === 'Aria2'" label="RPC 密钥">
        <el-input
            v-model.trim="props.config.downloadToolPassword"
            show-password
            autocomplete="new-password">
          <template #prefix>
            <el-icon class="el-input__icon">
              <Key/>
            </el-icon>
          </template>
        </el-input>
      </SettingsItem>
      <template v-else-if="props.config.downloadToolType === 'OpenList'">
        <SettingsItem label="Token">
          <el-input
              v-model.trim="props.config.downloadToolPassword"
              placeholder="OpenList-xxxxxx"
              show-password
              autocomplete="new-password">
            <template #prefix>
              <el-icon class="el-input__icon">
                <Key/>
              </el-icon>
            </template>
          </el-input>
          <br/>
          <el-text class="mx-1" size="small">
            请设置好 <strong>保存位置</strong> 才能通过测试<br/>
            请在 OpenList -> 设置-> 其他 -> 配置临时目录<br/>
            支持离线下载到 115、PikPak、迅雷云盘
          </el-text>
          <template v-if="props.config.delayedDownload < 1">
            <br/>
            <el-alert show-icon type="warning" :closable="false">
              <template #title>
                未设置 <strong>延迟下载</strong>
              </template>
            </el-alert>
          </template>
        </SettingsItem>
        <SettingsItem label="Driver">
          <el-select v-model="props.config['provider']" class="width-150">
            <el-option v-for="it in offlineList" :key="it.label" :label="it.label" :value="it.value"/>
          </el-select>
        </SettingsItem>
        <SettingsItem label="重试次数">
          <div>
            <el-input-number v-model="props.config['openListDownloadRetryNumber']" :min="-1"/>
            <br>
            <el-text class="mx-1" size="small">
              设置为 -1 将一直进行重试
            </el-text>
          </div>
        </SettingsItem>
        <SettingsItem label="离线超时">
          <el-input-number v-model:model-value="props.config['openListDownloadTimeout']" :min="1">
            <template #suffix>
              <span>分钟</span>
            </template>
          </el-input-number>
        </SettingsItem>
      </template>
      <template v-else>
        <SettingsItem label="用户名">
          <el-input
              v-model.trim="props.config.downloadToolUsername"
              placeholder="username"
              autocomplete="new-password">
            <template #prefix>
              <el-icon class="el-input__icon">
                <User/>
              </el-icon>
            </template>
          </el-input>
        </SettingsItem>
        <SettingsItem label="密码">
          <el-input
              v-model.trim="props.config.downloadToolPassword"
              placeholder="password"
              show-password
              autocomplete="new-password">
            <template #prefix>
              <el-icon class="el-input__icon">
                <Key/>
              </el-icon>
            </template>
          </el-input>
        </SettingsItem>
      </template>
      <SettingsItem>
        <div class="download-test-button">
          <el-button @click="downloadLoginTest" bg text :loading="downloadLoginTestLoading" icon="Odometer">测试
          </el-button>
        </div>
      </SettingsItem>
    </section>

    <OpenListImportSettings v-if="props.config.downloadToolType === 'OpenList'" :config="props.config"/>

    <section class="settings-section">
      <div class="settings-section-heading">
        <h3>保存与清理</h3>
      </div>
      <SettingsItem label="保存位置">
        <el-input v-if="openListSave" v-model.trim="props.config.downloadPathTemplate"
                  placeholder="/${title}/Season ${season}">
          <template #prepend>{{ openListRootLabel }}</template>
        </el-input>
        <el-input v-else v-model.trim="props.config['downloadPathTemplate']"/>
        <el-text v-if="openListSave" size="small" type="info">
          只填写媒体根目录后面的部分，例如 /${title}/Season ${season}
        </el-text>
        <div class="full-width margin-top-4" v-if="!testPathTemplate(props.config['downloadPathTemplate'])">
          <el-alert
              type="warning"
              show-icon
              :closable="false"
          >
            <template #title>
              你的 保存位置 并未按照模版填写, 可能会遇到下载位置错误
            </template>
          </el-alert>
        </div>
      </SettingsItem>
      <SettingsItem label="剧场版保存位置">
        <el-input v-if="openListSave" v-model.trim="props.config.ovaDownloadPathTemplate"
                  placeholder="/${title}">
          <template #prepend>{{ openListRootLabel }}</template>
        </el-input>
        <el-input v-else v-model.trim="props.config['ovaDownloadPathTemplate']"/>
        <el-text v-if="openListSave" size="small" type="info">
          同样只填写媒体根目录后面的部分，例如 /${title}
        </el-text>
        <div class="full-width margin-top-4" v-if="!testPathTemplate(props.config['ovaDownloadPathTemplate'])">
          <el-alert
              type="warning"
              show-icon
              :closable="false"
          >
            <template #title>
              你的 剧场版保存位置 并未按照模版填写, 可能会遇到下载位置错误
            </template>
          </el-alert>
        </div>
      </SettingsItem>
      <SettingsItem label="自动删除">
        <div>
          <el-switch v-model:model-value="props.config.delete"/>
          <br>
          <el-text class="mx-1" size="small">
            自动删除已完成的任务
            <br>
            如果同时开启了 <strong>备用rss功能</strong> 将会自动删除对应洗版视频, 以实现 <strong>主rss</strong> 的替换
          </el-text>
          <br>
          <el-checkbox v-model:model-value="props.config.awaitStalledUP"
                       :disabled="!props.config.delete"
                       label="等待做种完毕"/>
          <br>
          <el-checkbox v-model:model-value="props.config.deleteStandbyRSSOnly"
                       :disabled="!props.config.delete"
                       label="仅在主RSS更新后删除备用RSS"/>
          <br>
          <el-text class="mx-1" size="small">
            <strong>主RSS</strong> 将 <span class="download-danger-text">不会自动删除</span>，仅在其更新后删除对应备用RSS的任务与文件
          </el-text>
        </div>
      </SettingsItem>
    </section>

    <section class="settings-section">
      <div class="settings-section-heading">
        <h3>任务控制</h3>
      </div>
      <SettingsItem label="失败重试次数">
        <el-input-number v-model:model-value="props.config['downloadRetry']" :max="100" :min="3"/>
      </SettingsItem>
      <SettingsItem label="同时下载限制">
        <div>
          <el-input-number v-model:model-value="props.config.downloadCount" :min="0"/>
          <br/>
          <el-text class="mx-1" size="small">
            设置为 0 时不做限制
          </el-text>
        </div>
      </SettingsItem>
      <SettingsItem label="延迟下载">
        <el-input-number v-model:model-value="props.config.delayedDownload" :min="0">
          <template #suffix>
            <span>分钟</span>
          </template>
        </el-input-number>
      </SettingsItem>
      <SettingsItem label="优先保留">
        <div class="full-width">
          <el-switch v-model:model-value="props.config.priorityKeywordsEnable"/>
          <div>
            <el-text class="mx-1" size="small">
              启用多文件种子的文件优先保留过滤
            </el-text>
          </div>
          <div v-if="props.config.priorityKeywordsEnable">
            <PrioKeysView
                v-model:keywords="props.config.priorityKeywords"
                :import-global="false"
                :show-text="true"
            />
          </div>
        </div>
      </SettingsItem>
      <SettingsItem label="自定义标签">
        <CustomTagsView :config="props.config"/>
      </SettingsItem>
    </section>

    <section class="settings-section settings-section-advanced">
      <div class="settings-section-heading">
        <h3>高级设置</h3>
      </div>
      <el-collapse v-model="activeName">
        <el-collapse-item name="qBittorrent" title="qBittorrent 设置">
          <q-bittorrent-view v-if="activeName.indexOf('qBittorrent') > -1" :config="props.config"/>
        </el-collapse-item>
      </el-collapse>
    </section>
  </div>
</template>

<script setup>
import SettingsItem from "@/view/custom/SettingsItem.vue";
import OpenListImportSettings from "@/view/config/download/OpenListImportSettings.vue";
import {computed, onMounted, ref} from "vue";
import {ElMessage, ElText} from "element-plus";
import {Key, User} from "@element-plus/icons-vue";
import qBittorrentView from "@/view/config/download/qBittorrentView.vue";
import PrioKeysView from "@/view/config/PrioKeysView.vue";
import CustomTagsView from "@/view/config/CustomTagsView.vue";
import * as http from "@/js/http.js";

const offlineList = ref([
  {
    label: '115 开放平台',
    value: '115 Open'
  },
  {
    label: '115 网盘',
    value: '115 Cloud'
  },
  {
    label: '123 开放平台',
    value: '123 Open'
  },
  {
    label: '123 网盘',
    value: '123Pan'
  },
  {
    label: '迅雷',
    value: 'Thunder'
  },
  {
    label: 'PikPak',
    value: 'PikPak'
  }
])

const downloadLoginTestLoading = ref(false)
const downloadLoginTest = () => {
  downloadLoginTestLoading.value = true
  http.downloadLoginTest(props.config)
      .then(res => {
        ElMessage.success(res.message)
      })
      .finally(() => {
        downloadLoginTestLoading.value = false
      })
}

let testPathTemplate = (path) => {
  return new RegExp('\\$\{[A-z]+\}').test(path);
}

let openListRoot = computed(() => (props.config.openListStrmCloudRoot || '').replace(/\\/g, '/').replace(/\/+$/, ''))

let openListRootLabel = computed(() => openListRoot.value || '/115/Media/Animation/Link')

let openListSave = computed(() => props.config.downloadToolType === 'OpenList' && openListRoot.value)

let activeName = ref([])

const pluginTools = ref([])
onMounted(async () => {
  try {
    const res = await http.downloadTools()
    if (Array.isArray(res.data)) {
      pluginTools.value = res.data.filter(name => !['OpenList', 'qBittorrent', 'Transmission', 'Aria2'].includes(name))
    }
  } catch {
    ElMessage.warning('下载器插件列表加载失败，仍可使用内置下载器')
  }
})

let props = defineProps(['config'])
</script>

<style scoped>
.settings-section + .settings-section {
  margin-top: 28px;
  padding-top: 24px;
  border-top: 1px solid var(--el-border-color-extra-light);
}

.download-test-button {
  display: flex;
  width: 100%;
  justify-content: flex-end;
}

.download-danger-text {
  color: var(--el-color-danger);
}

.settings-section-advanced :deep(.el-collapse) {
  border-top: 0;
}

.download-settings-form :deep(.settings-section-heading) {
  margin-bottom: 18px;
}

.download-settings-form :deep(.settings-section-heading h3) {
  margin: 0;
  color: var(--el-text-color-primary);
  font-size: 15px;
  font-weight: 650;
  line-height: 1.4;
}

@media (max-width: 700px) {
  .settings-section + .settings-section {
    margin-top: 22px;
    padding-top: 20px;
  }

  .download-settings-form :deep(.settings-section-heading) {
    margin-bottom: 15px;
  }
}
</style>
