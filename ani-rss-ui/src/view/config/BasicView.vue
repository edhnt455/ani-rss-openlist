<template>
  <el-collapse v-model:model-value="activeName" accordion>
    <el-collapse-item name="page" title="页面设置">
      <PageView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="add" title="添加订阅">
      <AddView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="rename" title="重命名设置">
      <RenameView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="scrape" title="刮削设置">
      <ScrapeView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="rss" title="RSS设置">
      <RssView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="trackers" title="Trackers">
      <TrackersView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="emby" title="Emby">
      <SettingsItem label="Emby API 密钥">
        <el-input v-model.trim="props.config.embyImportApiKey" show-password autocomplete="new-password"/>
        <el-text size="small" type="info">供 Emby 媒体库读取和刷新通知使用</el-text>
      </SettingsItem>
    </el-collapse-item>
    <el-collapse-item name="bangumi" title="Bangumi">
      <BangumiView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="other" title="其他">
      <OtherView :config="props.config"/>
    </el-collapse-item>
    <el-collapse-item name="backup" title="备份">
      <BackupView :config="props.config"/>
    </el-collapse-item>
  </el-collapse>
</template>

<script setup>
import {ref} from "vue";
import PageView from "@/view/config/basic/PageView.vue";
import AddView from "@/view/config/basic/AddView.vue";
import RenameView from "@/view/config/basic/RenameView.vue";
import RssView from "@/view/config/basic/RssView.vue";
import TrackersView from "@/view/config/basic/TrackersView.vue";
import OtherView from "@/view/config/basic/OtherView.vue";
import BangumiView from "@/view/config/basic/BangumiView.vue";
import BackupView from "./basic/BackupView.vue";
import ScrapeView from "./basic/ScrapeView.vue";
import SettingsItem from "@/view/custom/SettingsItem.vue";

let activeName = ref('page')

let props = defineProps(['config'])
</script>
