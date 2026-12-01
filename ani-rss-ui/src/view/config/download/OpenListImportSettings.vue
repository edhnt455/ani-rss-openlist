<template>
  <section class="settings-section">
    <div class="settings-section-heading"><h3>STRM 自动生成</h3></div>
    <SettingsItem label="订阅自动处理">
      <el-switch v-model="config.openListImportEnabled"/>
      <el-text size="small" type="info">订阅共用一个队列，各番轮流处理一集，STRM 文件出现后开始下一任务。</el-text>
    </SettingsItem>
    <template v-if="config.openListImportEnabled">
      <SettingsItem label="MoviePilot 地址">
        <el-input v-model.trim="config.moviePilotHost" placeholder="http://moviepilot:3001"/>
      </SettingsItem>
      <SettingsItem label="MoviePilot API Key">
        <el-input v-model.trim="config.moviePilotApiKey" show-password autocomplete="new-password"/>
      </SettingsItem>
      <SettingsItem label="OpenList 媒体根目录">
        <el-input v-model.trim="config.openListStrmCloudRoot" placeholder="/115/Media/Animation/Link"/>
        <el-text size="small" type="info">保存位置和剧场版保存位置会自动加在这个目录后面。这里填 /115/Media/Animation/Link 时，保存位置只需填 /${title}/Season ${season}。</el-text>
      </SettingsItem>
      <SettingsItem label="115 媒体根目录">
        <el-input v-model.trim="config.moviePilotPanRoot" placeholder="/Media/Animation/Link"/>
        <el-text size="small" type="info">填写上面目录在 115 网盘中的实际路径。</el-text>
      </SettingsItem>
      <SettingsItem label="STRM 输出目录">
        <el-input v-model.trim="config.openListStrmRoot" placeholder="/volume4/Media/Animation/Strm"/>
        <el-text size="small" type="info">MP 和 Ani-RSS 使用同一个绝对路径，将 /volume4/Media:/volume4/Media 挂载到两个容器。</el-text>
      </SettingsItem>
      <SettingsItem label="STRM 单次等待超时">
        <el-input-number v-model="config.openListImportTimeoutMinutes" :min="1" :max="1440" :precision="0">
          <template #suffix>分钟</template>
        </el-input-number>
        <el-text size="small" type="info">失败或超时自动重试 3 次，仍失败则继续其他任务，可在分集管理重试。</el-text>
      </SettingsItem>
      <SettingsItem label="连接检查">
        <el-button :loading="loading" @click="test">测试 MoviePilot 与目录</el-button>
        <el-text size="small" type="info">MP 需要启用 P115StrmHelper 并登录 115。刮削和 Emby 刷新使用插件中的媒体服务器设置，在后台继续执行。</el-text>
      </SettingsItem>
    </template>
  </section>
</template>

<script setup>
import {ref} from "vue";
import {ElMessage} from "element-plus";
import SettingsItem from "@/view/custom/SettingsItem.vue";
import {testOpenListImport} from "@/js/http.js";

const {config} = defineProps({config: {type: Object, required: true}})
const loading = ref(false)

async function test() {
  loading.value = true
  try {
    const {openListStrmRoot, moviePilotHost, moviePilotApiKey, openListStrmCloudRoot, moviePilotPanRoot} = config
    await testOpenListImport({openListStrmRoot, moviePilotHost, moviePilotApiKey, openListStrmCloudRoot, moviePilotPanRoot})
    ElMessage.success('STRM 目录可读取，MoviePilot 插件已启用且 115 客户端已初始化')
  } catch {
    // The API client shows the error message.
  } finally {
    loading.value = false
  }
}
</script>
