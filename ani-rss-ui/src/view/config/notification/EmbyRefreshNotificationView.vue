<template>
  <template v-if="notificationConfig['notificationType'] === 'EMBY_REFRESH'">
    <SettingsItem label="EmbyHost">
      <el-input v-model="notificationConfig['embyHost']" placeholder="http://x.x.x.x:8096"/>
    </SettingsItem>
    <SettingsItem label="Emby API 密钥">
      <el-text size="small" type="info">使用「基本设置 → Emby」中的共用密钥</el-text>
    </SettingsItem>
    <SettingsItem label="媒体库">
      <div>
        <el-checkbox-group v-model="notificationConfig['embyRefreshViewIds']">
          <el-checkbox
              v-for="view in views"
              :key="view.id"
              :label="view.name"
              :value="view.id"/>
        </el-checkbox-group>
        <div>
          <el-button :loading="getEmbyViewsLoading" bg icon="Refresh" text @click="getEmbyViews"/>
        </div>
      </div>
    </SettingsItem>
    <SettingsItem label="延迟">
      <el-input-number v-model="notificationConfig['embyDelayed']"
                       class="notification-input-width"
                       :min="0">
        <template #suffix>
          <span>秒</span>
        </template>
      </el-input-number>
    </SettingsItem>
  </template>
</template>

<script setup>
import SettingsItem from "@/view/custom/SettingsItem.vue";
import {ref, watch} from "vue";
import * as http from "@/js/http.js";

const views = ref([])

const getEmbyViewsLoading = ref(false)

const getEmbyViews = () => {
  getEmbyViewsLoading.value = true
  http.getEmbyViews({...props.notificationConfig, embyApiKey: props.config.embyImportApiKey ?? ''})
      .then(res => {
        views.value = res.data
      })
      .finally(() => {
        getEmbyViewsLoading.value = false
      })
}

let props = defineProps(['notificationConfig', 'config'])

watch(() => [props.notificationConfig, props.notificationConfig.notificationType], () => {
  views.value = []
  if (props.notificationConfig.notificationType === 'EMBY_REFRESH'
      && props.notificationConfig.embyHost && props.config.embyImportApiKey) {
    getEmbyViews()
  }
}, {immediate: true})
</script>
