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

当前基于上游 `v3.3.3`（提交 `22f98c03bd94192ed3f2f2a8c4658b8afc223579`），支持 OpenList 合集下载（沿用合集预览、匹配/排除规则、集数偏移及重命名模板），以及 Ani-RSS 创建的 OpenList 任务列表、进度和标签持久化，云端重命名与移动、完成通知、删除及保存路径调整。接口按 [OpenList v4.2.6 官方文档](https://doc.oplist.org/api/apidocs)核对，具体改动见 [兼容路线与实现记录](docs/openlist-compat-evaluation.md)。维护者已持续在实际 OpenList 环境中测试，确认可正常使用。

**批量添加订阅：** 上游 `.45` 支持逐项编辑后确认添加，解析失败的条目可单独重试；同番剧选中的其他 RSS 作为备用 RSS，分别计算集数偏移。上游已移除“自动复制主 RSS 至备用 RSS”开关，已有订阅的备用 RSS 记录继续保留。

**OpenList 完成恢复：** 普通下载提交时保存种子中的视频、字幕路径及大小。即使离线任务报错或提示重复链接，原任务目录的文件完整时仍会继续归档，验证目标文件后保存完成状态；重试沿用原任务，不重复提交。旧失败任务会尝试从原种子缓存补回计划，因此请先保留任务记录、种子缓存和暂存文件。普通多视频种子请使用合集下载；没有种子元数据时不会仅凭某个视频存在就认定完成。

**下载任务清理：** WebUI 的“下载”页支持逐个“删除任务”；“失败”标签页可一键“清理失败任务”。这些操作删除任务和记录，保留已下载文件，不会删除订阅或种子缓存。OpenList 已确认归档成功的任务会自动删除没有任何文件的暂存目录；清除下载任务后仍会保留独立的待清理记录，目录读取或删除失败时至少间隔五分钟重试，重启后继续。未完成任务和仍含文件的目录保留。旧版已清除任务记录的孤立目录无法恢复对应关系，需在确认任务结束且目录为空后手动清理一次。OpenList 后台已不存在的历史失败任务也可清理，无需手工修改 `openlist-tasks.json`。后台状态查询或删除失败时保留记录并提示重试；批量清理会跳过已恢复的任务。持续启用的订阅仍可能按原有规则发起后续下载。

推送更新到 `main` 时，`OpenList check` 自动运行，先跑 OpenList 相关测试，再执行 `mvn package -DskipTests` 确认能编译打包。两步都通过后，推送 `release-v<版本>`。这个版本已经发布过时，补丁号加一并提交新版本，再推送新标签。已有标签不移动。当前代码版本 `3.3.6`，发布时对应 `release-v3.3.6` 和 `registry.cn-hangzhou.aliyuncs.com/skyhook-image/ani-rss-openlist:3.3.6`。规则见 [Docker 镜像说明](docker/README.md)。

**上游自动同步已暂停。** GitHub 上的同步工作流已禁用，配置中的定时触发已移除。保留相关代码和手动入口，供以后恢复。说明见 [上游同步说明](docs/upstream-sync.md)。

OpenList 没有通用的做种比率、上传限速与全局 Tracker API；这些 qBittorrent 功能无法在 OpenList 后端等价实现。上游文档适用于通用功能，OpenList 的差异以本仓库记录为准。

### OpenList 订阅自动生成 STRM

MoviePilot 和 Ani-RSS 的 Docker Compose 都使用相同的宿主机绝对路径：

```yaml
volumes:
  - /volume4/Media:/volume4/Media
```

在「设置 → 下载 → STRM 自动生成」启用「订阅自动处理」，填写 MoviePilot **后端**地址（通常为 `http://moviepilot:3001`）和 API Key。MP 中需启用 P115StrmHelper、配置有效的 115 登录信息，并选择需要刷新的媒体服务器。点击「测试 MoviePilot 与目录」会读取插件状态并检查 Ani-RSS 是否能读取输出目录，不会下载或生成文件。

默认路径如下，下载模板需另行填写到下载设置中：

| 用途 | 路径 |
|---|---|
| Ani-RSS 下载模板 | `/${title}/Season ${season}`，自动加在 OpenList 媒体根目录后面 |
| OpenList 媒体根目录 | `/115/Media/Animation/Link` |
| 对应的 115 网盘根目录 | `/Media/Animation/Link` |
| MP 输出、Ani-RSS 读取 STRM | `/volume4/Media/Animation/Strm` |

这里 `/115` 对应 115 网盘根目录。程序按目录边界替换 OpenList 前缀，调用插件的文件接口 `api_strm_sync_creata`，保留番剧和季目录结构。MP 的输出路径与 Ani-RSS 的读取路径完全一致。旧默认值 `/strm` 会迁移为上述宿主机绝对路径；升级时请同步调整两个容器的挂载。自定义路径保留原值。

STRM 请求成功后，还会向 MoviePilot v3 登记一条整理记录：目标是 115 视频路径，身份是订阅上的 TMDB 编号、季和集，标题用 TMDB 名称（没有时用订阅标题）。P115StrmHelper 的联动删除靠这条记录查找网盘文件，只认存储名解析后的 `u115`、`115网盘Plus` 或 `CloudDrive储存`。设置里的「MoviePilot 115 存储」默认是 `115网盘Plus`，应与 MoviePilot 里该网盘的存储名一致。登记失败会写在分集详情里并自动再试 3 次，不撤销已经生成的 STRM；次数用完后可点「重试登记」。MoviePilot v2 没有这个接口，STRM 仍标记成功，联动删除无法匹配。

普通 RSS 订阅共用一个串行队列，各番轮流处理一集，同番按集数升序。OpenList 下载后先完成云端重命名、移动和完整性核验，再请求 MP 生成本集 STRM。每两秒检查一次，**对应 STRM 文件存在就标记成功并开始下一任务**，无需等待 MP 请求返回、刮削结束或 Emby 入库。刮削和媒体服务器刷新由 MP 在后台继续执行；已有对应 STRM、且没有经过本次生成的旧集数直接视为完成，不会补登记整理记录。手动合集和 OVA／剧场版保留原有下载流程。

未生成 STRM 的集数只核对当前生效的下载目录（订阅自定义位置优先）。找到唯一可用的本集视频就复用；确认缺失才补下载，目录读取失败不视为缺失，多份匹配则列出候选并等待人工处理。改模板不会移动或删除旧文件，也不会中断已经开始的下载；已发出的 MP 请求生成了对应 STRM 仍算成功。

下载和 STRM 生成阶段各自动重试 3 次（加首次共 4 次），STRM 单次等待默认 30 分钟，可在设置中调整。未终止的分集实际切换目录时，两阶段的次数重新计算；已经失败的分集仍需点「重试本集」。失败会记录原因、通知并继续其他任务。MP 配置或共享目录不完整时保留队列并提示补充设置。分集进度、轮转位置及尝试次数保存在配置目录的 `openlist-episodes.json`，重启后按已保存阶段恢复，已提交的生成请求先等待文件或超时再重试。

通知沿用订阅开关和当前渠道，「下载完成」或「STRM 已生成」均可接收成功提醒；旧「Emby 已入库」事件选择继续兼容。后台刮削／刷新错误记录在日志中，不撤销已确认的 STRM 成功状态。独立的 Emby 刷新通知仍可使用「基本设置 → Emby」的共用密钥。

部署前停止 Ani-RSS 并备份配置目录中的 `config.v2.json`、`openlist-episodes.json` 和 `openlist-tasks.json`，然后更新镜像及上述挂载，启动后填写 MP 配置、测试并保存。无需数据库迁移或新增环境变量。本地构建可执行 `mvn package`，生成的程序位于 `ani-rss-application/target/ani-rss.jar`。如需回退，停止新版、恢复旧镜像及升级前的这三份记录，再启动并核对任务；云盘视频和 STRM 文件均保留。新版分集状态包含 `GENERATING`，回退时需同时恢复分集记录。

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

**上游 v3.3.1–v3.3.3：** 优化合集添加、Bangumi 选择、订阅管理及下载预览页面，更新前后端依赖，支持 ani-rss-desktop 托管更新。旧 Java 系统托盘、`--gui`、开机自启、系统通知及旧 EXE/DMG 打包随上游移除。OpenList、MoviePilot STRM、Emby 共用密钥和 ACR 发布流程继续保留；Docker/NAS 沿用现有挂载、配置与启动命令。
