ANI-RSS OpenList 3.3.3，完整同步上游 v3.3.3（22f98c03bd94192ed3f2f2a8c4658b8afc223579）。

- 同步合集添加、Bangumi 选择、订阅管理及下载预览页面优化，保留 OpenList 合集下载说明。
- 更新前后端依赖，支持 ani-rss-desktop 托管更新。沿用上游移除旧 Java 系统托盘、--gui、开机自启、系统通知及旧 EXE/DMG 打包的调整。
- 保留原生 OpenList 下载器、合集预览与归档、任务持久化、失败及重启恢复、按渠道去重的完成通知。
- 保留 MoviePilot 自动生成 STRM、分集轮转与重试、Emby 共用 API 密钥，以及现有 OpenList 检查和阿里云 ACR 发布流程。

Docker/NAS 沿用现有配置、挂载方式和启动命令，无新增环境变量或数据库迁移。升级前备份完整配置目录，包括 config.v2.json、openlist-tasks.json、openlist-episodes.json、通知记录及种子缓存。若回退，停止新版并同时恢复旧镜像与升级前的配置目录；云端视频和 STRM 文件保留。
