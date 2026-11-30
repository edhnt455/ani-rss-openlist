<div align="center">
<img alt="icon-512.png" height="80" src="ani-rss-ui/public/icon-512.png"/>
<h1 align="center" style="margin-top: 0">ANI-RSS OpenList</h1>
<p align="center">
<strong>基于RSS自动追番、订阅、下载、刮削、洗版</strong>
</p>

[上游快速开始](https://docs.wushuo.top/start)
|
[上游使用文档](https://docs.wushuo.top/add-rss)
|
[上游 Docker 部署](https://docs.wushuo.top/deploy/docker)
|
[常见问题](https://docs.wushuo.top/faq)
|
[参与开发](https://docs.wushuo.top/dev/basic)

[![GitHub](https://img.shields.io/badge/-GitHub-181717?logo=github)](https://github.com/KKKKeybird/ani-rss-openlist)
![GitHub License](https://img.shields.io/github/license/KKKKeybird/ani-rss-openlist)
[![OpenList compatibility check](https://github.com/KKKKeybird/ani-rss-openlist/actions/workflows/openlist-check.yml/badge.svg)](https://github.com/KKKKeybird/ani-rss-openlist/actions/workflows/openlist-check.yml)
[![telegram](https://img.shields.io/static/v1?label=telegram&amp;message=ani-rss&amp;color=blue)](https://t.me/ani_rss)

</div>

项目结构和下载流程见 [项目梳理](docs/project-overview.md)。

## 关于这个 fork

这是基于 [ANI-RSS 上游项目](https://github.com/wushuo894/ani-rss) 的社区维护 fork。这里的 `main` 持续维护原生 OpenList 下载器，供需要 OpenList 的用户跟踪和贡献；它不是上游官方发布版本。

当前基于上游 `v3.2.63`，支持 OpenList 合集下载（沿用合集预览、匹配/排除规则、集数偏移及重命名模板），以及 Ani-RSS 创建的 OpenList 任务列表、进度和标签持久化，云端重命名与移动、完成通知、删除及保存路径调整。接口按 [OpenList v4.2.6 官方文档](https://doc.oplist.org/api/apidocs)核对，具体改动见 [兼容路线与实现记录](docs/openlist-compat-evaluation.md)。维护者已持续在实际 OpenList 环境中测试，确认可正常使用。

**批量添加订阅：** 上游 `.45` 支持逐项编辑后确认添加，解析失败的条目可单独重试；同番剧选中的其他 RSS 作为备用 RSS，分别计算集数偏移。上游已移除“自动复制主 RSS 至备用 RSS”开关，已有订阅的备用 RSS 记录继续保留。

**OpenList 完成恢复：** 普通下载提交时保存种子中的视频、字幕路径及大小。即使离线任务报错或提示重复链接，原任务目录的文件完整时仍会继续归档，验证目标文件后保存完成状态；重试沿用原任务，不重复提交。旧失败任务会尝试从原种子缓存补回计划，因此请先保留任务记录、种子缓存和暂存文件。普通多视频种子请使用合集下载；没有种子元数据时不会仅凭某个视频存在就认定完成。

**下载任务清理：** WebUI 的“下载”页支持逐个“删除任务”；“失败”标签页可一键“清理失败任务”。这些操作只删除任务和记录，保留已下载文件及暂存目录，不会删除订阅或种子缓存。OpenList 后台已不存在的历史失败任务也可清理，无需手工修改 `openlist-tasks.json`。后台状态查询或删除失败时保留记录并提示重试；批量清理会跳过已恢复的任务。持续启用的订阅仍可能按原有规则发起后续下载。

推送到 `main` 或手动运行 `openlist-check` 时，工作流先跑 OpenList 相关测试，再执行 `mvn package -DskipTests` 确认能编译打包。两步都通过后，把标签 `release-v<版本>-openlist` 指到这次提交。版本 `3.2.63` 对应 `release-v3.2.63-openlist`，阿里云 ACR 据此构建 `registry.cn-hangzhou.aliyuncs.com/skyhook-image/ani-rss-openlist:3.2.63-openlist`。Pull Request 只做测试和编译检查。规则见 [Docker 镜像说明](docker/README.md)。

**上游自动同步已关闭。** 不再定时跟随上游、自动创建同步 PR 或自动合并。仅在仓库所有者明确要求时手动获取选定的上游正式版本，优先保留 OpenList 功能，修复冲突并验证合集等回归后再合并。云端维护定时任务也已暂停，不会因空轮询消耗 Codex 额度。

OpenList 没有通用的做种比率、上传限速与全局 Tracker API；这些 qBittorrent 功能无法在 OpenList 后端等价实现。上游文档适用于通用功能，OpenList 的差异以本仓库记录为准。

### 从 OpenList 跟踪到 Emby 入库

如果 MoviePilot 会把云盘视频生成 STRM 给 Emby，在 Ani-RSS 容器的 `volumes` 下增加一条只读挂载，例如：

```yaml
volumes:
  - /volume4/Media/Animation/Strm:/strm:ro
```

打开「设置 → 下载 → Emby 入库跟踪」，启用「逐集处理」。填写 Ani-RSS 的 STRM 目录 `/strm`、Emby 容器内同一目录的路径、Emby 地址和 API 密钥。点「测试并读取媒体库」，选中动漫库后保存。文件按番剧目录、季和集匹配，例如 `碧蓝之海 (2018)/Season 3/碧蓝之海 - S03E01 - 第 1 集.strm`。Emby 的目录映射可以使用另一个根路径。在 Emby 维持媒体库实时监控或定时扫描，Ani-RSS 读取入库结果。

点击订阅封面可查看各集的归档、STRM 生成和入库状态。启用逐集处理后，Ani-RSS 从 RSS 提供的最早未入库集开始，同一部番的下一集要等当前集确认入库。已有的入库条目直接登记。默认每分钟检查一次，等待超过 30 分钟时提醒一次并继续检查。可以把设置中的回调地址添加到 Emby 的「新媒体已添加」Webhook，让 Ani-RSS 提前核对。

通知沿用订阅开关和已启用的通知渠道。「下载完成」或「Emby 已入库」订阅入库成功提醒，「错误」订阅超时和失败提醒。下载或归档失败时，在分集管理里点「重试本集」。云盘已归档后，可在 MoviePilot 或 Emby 处理，再点「重新检查」。分集记录保存于配置目录的 `openlist-episodes.json`，与 OpenList 下载任务记录分开保存。

### OpenList 合集下载

在设置中选择 OpenList、配置地址、令牌和 Driver 后，从订阅页「添加合集」上传种子，先预览再开始。任务提交后返回，进度与错误在下载列表查看；离线任务完成后按预览逐文件重命名、移动，并确认目标文件名及大小后标记完成。文件映射与整理计划持久化，服务重启后可继续。

OpenList 通用离线 API 不支持 qBittorrent 的种子内文件优先级，因此会下载完整种子，匹配/排除只影响最终归档。被排除的文件留在下载目录下的 `.ani-rss-openlist-*` 暂存目录供手动处理。空预览、重复目标名、目标已存在、源文件缺失或路径不唯一时拒绝操作，避免覆盖和错配。合集采用预览中的文件名，与 qBittorrent 合集行为一致。

## 上游项目说明（保留）

![image](https://github.com/wushuo894/ani-rss-docs/raw/main/docs/image/screenshot/screenshot.webp#gh-light-mode-only)
![image](https://github.com/wushuo894/ani-rss-docs/raw/main/docs/image/screenshot/screenshot-dark.webp#gh-dark-mode-only)

## 其他

[关于不接受“纯 AI 生成”的 Pull Request 的说明](https://github.com/wushuo894/ani-rss/discussions/685)

### 推广须知

请不要在 **B站** 或 **中国大陆社交平台** 发布 视频/文章 宣传本项目

如确实有需要请尽量使用简称: **ASS**

### 相关文章

- [猫猫博客 Docker 部署 ani-rss 实现自动追番](https://catcat.blog/docker-ani-rss.html)

- [从零开始的NAS生活 第四回：ANI-RSS，自动追番！](https://www.wtsss.fun/archives/qhaQ3M7v)

- [自动化追番计划](http://jinghuashang.cn/posts/8f622332.html)

- [ANI-RSS：自动追番新姿势！](https://www.himiku.com/archives/ani-rss.html)

- [📺 彻底解放双手！2025年最新 Ani-RSS + qBittorrent 全自动追番保姆级教程](http://www.nuan1145.eu.cc/archives/wei-ming-ming-wen-zhang-75sNBWk0)

### 贡献者

<a href="https://github.com/wushuo894/ani-rss/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=wushuo894/ani-rss" alt="contributors" />
</a>

## 爱发电

<a href="https://ifdian.net/a/wushuo894" target="_blank">
  <img src="https://github.com/wushuo894/ani-rss-docs/raw/main/docs/image/support_ifdian.svg" alt="support_ifdian">
</a>

您的每一次 star ⭐ 和 赞助 🎁 都是我持续优化的动力。让我们一起维护这个用爱发电的项目！

## 免责声明

### 项目性质

本工具为中立性技术辅助工具，通过自动化程序抓取互联网公开分享的种子文件链接 (非存储内容)，并向用户指定的下载工具 (如
qBittorrent、Transmission、Aria2 等)推送任务指令。工具本身不具备资源存储、分发及内容审查功能

### 用户责任

- 合法性承诺：用户需确保下载行为及文件使用符合所在国家/地区的《著作权法》《网络安全法》等法规，禁止用于盗版、非法传播等用途
- 自担风险：种子文件的合法性、安全性（如病毒、违规内容）由资源提供方独立负责，用户需自行验证并承担由此引发的法律与经济风险

### 开发者免责

- 技术中立性：开发者仅维护工具的功能实现，不参与种子文件的内容控制、编辑或优化，亦无法保证链接有效性、完整性与获取速率
- 免责范围
    - 用户因使用第三方种子导致的设备损害、数据丢失或法律纠纷
    - 因网络政策、技术更新或源站限制造成的服务中断或功能失效
- 例外追责
    - 若监管机构认定本工具违背技术中立原则，开发者保留终止服务的权利

## Sponsors

<img src="https://docs.wushuo.top/assets/sharon-networks.5DoCcrXN.webp" width="300" alt="Sharon Networks"/>

### 🚀 Sponsored by SharonNetworks

本项目的构建与发布环境由 SharonNetworks 提供支持 —— 专注亚太顶级回国优化线路，高带宽、低延迟直连中国大陆，内置强大高防 DDoS
清洗能力。

SharonNetworks 为您的业务起飞保驾护航！

#### ✨ 服务优势

* 亚太三网回程优化直连中国大陆，下载快到飞起
* 超大带宽 + 抗攻击清洗服务，保障业务安全稳定
* 多节点覆盖（香港、新加坡、日本、台湾、韩国）
* 高防护力、高速网络；港/日/新 CDN 即将上线

想体验同款构建环境？欢迎 [访问 Sharon 官网](https://sharon.io) 或 [加入 Telegram 群组](https://t.me/SharonNetwork)
了解更多并申请赞助。

[<img alt="image" src="https://github.com/wushuo894/ani-rss-docs/raw/main/docs/image/support.nodeget.com_page_promotion_id%3D88.webp" width="300"/>](https://yxvm.com/)

[NodeSupport](https://github.com/NodeSeekDev/NodeSupport) 赞助了本项目

[![Powered by DartNode](https://dartnode.com/branding/DN-Open-Source-sm.png)](https://dartnode.com "Powered by DartNode - Free VPS for Open Source")


### OpenList 文件名与通知恢复

种子文件名按 UTF-8 解码，保留原始 info 字节计算 hash。历史乱码计划只在原暂存目录中存在唯一、大小吻合的正常文件名时自动修复；不会仅凭视频存在就认定完成。远端任务消失后保留记录和文件，状态查询退避五分钟，仍继续检查文件。核对不通过时每五分钟记录预期文件与实际文件的差异。

完成通知在渠道返回成功后才写入去重标签，返回 false 或异常都会按配置重试。各渠道的成功记录持久化到配置目录 `cache/notification-deliveries.json`；部分渠道失败时只补发失败渠道，失败轮次之间间隔五分钟。自动任务清理等待通知处理确认。没有启用通知的订阅或渠道会明确按配置跳过。渠道成功仅代表邮件等已交给对应发送接口，不代表收件箱最终送达。既有完成标签保留，升级不会批量重发历史通知。

**OpenList 合集完成通知（r2）：** 添加合集时独立保存番剧和通知开关，不需要创建 RSS 订阅，也不会参与 RSS 更新或订阅完结迁移。归档核验完成后，按当前启用的“下载完成”渠道发送，沿用按渠道重试和持久化去重。旧版合集没有保存番剧信息时，使用任务名称、字幕组和实际保存目录通知；缺失资料留空。升级后仍保留的已完成、尚无完成标签的合集会尝试发送通知，已有完成标签不重放。云端合集跳过仅适用于本地目录的“文件移动”和“OpenList 上传”渠道。WebUI 删除任务后保留文件，但不再为该任务发送通知。

**上游 v3.2.53–v3.2.57：** 同步 MCP 订阅解析、预览、添加、编辑和删除工具，新增 Auto/Bangumi 自动偏移选择；主/备用 RSS 保持独立偏移。Bangumi 模式跟随正篇连续编号，并按上游规则在跨季连续编号时设为第 1 季。同步日期解析、重命名和首页删除刷新修复，OpenList 的合集及独立完成通知继续保留。

**上游 v3.2.58–v3.2.60：** 新增 AstrBot 文本/封面图文通知，优化通知管理页面及启用状态操作，更新 AnimeGarden 封面接口。新增字段不改变旧渠道的完成通知去重记录。Linux 安装脚本及启动补下载使用本 fork 的 Release，保留 OpenList 支持。

**上游 v3.2.61–v3.2.63：** WASM 播放器按需加载。用户名和密码均为默认值时，登录后可从提醒进入安全设置。同步后端和前端依赖更新，继续支持原生 OpenList。
