# Emby 共用 API 密钥验证

日期：2026-11-30。

## 行为与兼容

- API 密钥统一在「设置 → 基本设置 → Emby」填写，入库跟踪和媒体库刷新使用同一份。
- 沿用全局字段 `embyImportApiKey`，已有入库配置无需改字段。该字段为空时，从第一个密钥非空的 Emby 刷新通知迁移；已有全局密钥优先。
- 加载及保存配置时清除 Emby 刷新通知中的旧密钥，避免更换或清空共用密钥后恢复旧值。其他类型通知的配置保持原值。
- 读取媒体库和测试通知可以使用当前页面尚未保存的共用密钥，不修改服务端已保存的配置。

## 已通过

- `ani-rss-ui` 下执行 `npm run build`，生产构建通过。构建仍提示播放器依赖的 CommonJS 和大文件警告。
- 后端源码和全部测试源码编译通过。下列测试共 19 项通过，失败及错误均为 0：
  - `EmbySharedApiKeyTest`：7 项，覆盖旧配置加载、保存及重载，迁移优先级，密钥更换和清空，两个功能的请求头，以及未保存配置的测试请求。
  - `OpenListUpstreamCompatibilityTest`：11 项。
  - `CompletionDispatchTest`：1 项。
- `git diff --check` 通过。
- 已将 `EmbySharedApiKeyTest` 加入现有 CI 测试清单。

本机验证命令：

```sh
mvn -o -B \
  -Daether.syncContext.named.factory=rwlock-local \
  -Dskip.installnodepnpm=true -Dskip.pnpm=true \
  '-DargLine=-javaagent:/Users/apple/.m2/repository/org/mockito/mockito-core/5.24.0/mockito-core-5.24.0.jar' \
  -pl ani-rss-application -am \
  -Dtest=EmbySharedApiKeyTest,CompletionDispatchTest,OpenListUpstreamCompatibilityTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

只读 Maven 缓存使用进程内锁；前端已单独构建，因此跳过 Maven 的 Node 下载和 pnpm 步骤。显式加载 Mockito agent 以适应当前沙箱对动态附加的限制。

## 未覆盖与回退

当次沙箱禁止本地端口监听，`EpisodeImportServiceTest` 和 `Upstream360NotificationTest` 的 HTTP 集成测试因 `SocketException: Operation not permitted` 未完成。新增测试在 HTTP 请求边界模拟响应并核对 `X-Emby-Token`，未连接真实 Emby，也未执行浏览器人工操作。现有 HTTP 集成测试仍保留在 CI。

无数据库或环境变量变化。新版保存配置后会移除 Emby 刷新通知内的旧密钥；如需回退到仍使用独立密钥的旧版，应同时恢复升级前的 `config.v2.json`。

# RSS 订阅 → MoviePilot STRM 验证

日期：2026-12-01。以下结果对应本次实现；本次环境允许本地 HTTP 监听。

## 实现与兼容

- 普通 RSS 订阅全局串行、跨番轮转，每番按集数升序；手动合集及 OVA／剧场版沿用既有流程。
- 核验云端归档后，按实际视频路径调用 P115StrmHelper 文件接口，逐文件启用刮削及媒体服务器刷新。HTTP 请求在独立线程继续，文件出现即转为 `STRM_READY`，不查询 Emby。
- MP 与 Ani-RSS 共用宿主机绝对路径，默认 `/volume4/Media/Animation/Strm`。旧默认 `/strm` 加载时迁移；自定义根目录保留。OpenList 与 115 根目录按路径段边界匹配，禁止越界。
- 下载与生成阶段首次加三次重试，持久化次数、阶段、请求开始时间和轮转序号；失败跳过，手动重试已归档任务复用原视频。重启先等待已提交的生成请求，避免立即重复提交。
- 旧 `IMPORTED` 终态及原入库事件订阅继续兼容，成功通知文本改为 STRM；分集状态与下载列表的整体成功状态一致，批量清理前重新核对状态。
- MP 地址、Key 或目录缺失时保留队列、提示补充配置，不下载或耗尽重试。原 Emby 共用 API Key 和独立刷新通知保留。

## 已通过

- `npm run build`：生产前端构建通过。保留已有大文件／CommonJS 相关构建提示。
- 完整 Maven `package`：177 项测试，失败 0、错误 0、跳过 0；前后端打包通过，生成 `ani-rss-application/target/ani-rss.jar`。
- `EpisodeImportServiceTest` 10 项：跨番轮转、MP 刮削请求未返回时凭文件放行、API 成功但无文件时阻塞、跨重启重试预算、超时失败跳过、任意失败集手动重试、已归档不重新下载、生成阶段恢复、存在空 STRM 即完成、错误番剧／季集匹配、并发唤醒与未配置保护。
- `MoviePilotStrmClientTest` 7 项：本地真实 HTTP 请求验证 URL 编码后的 Key、文件级参数、目录映射、部分成功／业务失败、只读插件状态、错误响应及密钥不泄漏、目录边界与输入校验。
- `OpenListRecoveryTest` 17 项：包括重试失败的远端任务使用原任务 ID，不重复提交磁力。
- `DownloadTaskDeletionTest` 7 项：包括 STRM 阶段失败与已恢复任务在清理前重新核对，保留文件。
- 其余现有合集、通知、兼容、云盘完整性、重命名及 Emby 共用密钥测试均通过。修复既有 CompletionDispatchTest 的静态初始化顺序依赖。
- 隔离启动最终 JAR，使用临时配置目录和本地模拟 MP 服务，经 ego-browser 验证登录、打开设置、启用新表单、默认路径、目录缺失错误、连接成功反馈、保存及刷新后的配置回显。未向真实服务提交任务。浏览器和临时服务均在验证后关闭。
- `git diff --check` 通过。新增 MP 客户端测试已加入 CI。

本地执行命令（前端已先独立构建）：

```sh
npm --prefix ani-rss-ui run build
mvn -o -B \
  -Daether.syncContext.named.factory=rwlock-local \
  -Dskip.installnodepnpm=true -Dskip.pnpm=true \
  '-DargLine=-javaagent:/Users/apple/.m2/repository/org/mockito/mockito-core/5.24.0/mockito-core-5.24.0.jar' \
  package
```

## 实际部署边界

未连接真实 NAS、OpenList、115、MoviePilot 或 Emby，未推送远程仓库或部署镜像。实际插件登录有效性、MP 输出目录的写权限及插件中的媒体服务器设置需在部署后联调确认。部署、挂载、配置备份及回退步骤见 README「OpenList 订阅自动生成 STRM」。

## 分集归档失败排查

- 只读核对部署配置、分集记录和 115 目录，确认旧视频在 `Normal`，超出配置的 `Link` 根目录。另有一集已移到 `Link` 并改名，旧记录仍指向 `Normal`。这两类错误均可在向 MoviePilot 发送请求前发生。
- 归档核对与取文件使用同一份 OpenList 列表。旧任务重新核对时，若文件已移到当前配置的下载目录，按同季同集和记录中的大小匹配唯一视频。新的离线任务会先检查下载目录是否位于 STRM 使用的根目录内。
- 分集详情及 Ani-RSS 日志记录缺失文件、大小差异、路径不符或实际的 MoviePilot 错误码。日志不记录请求 URL 和密钥。
- Maven `package` 通过，184 项测试通过。覆盖旧任务复用、路径冲突前置检查、归档与插件错误详情和密钥脱敏。部署配置及 115 文件保持原样。

# 上游 v3.3.3 合并验证

日期：2026-12-02。合并目标为上游 `main` 提交 `22f98c03bd94192ed3f2f2a8c4658b8afc223579`，本 fork 版本统一为 `3.3.3`。

## 合并与兼容

- 完整合入上游合集/Bangumi/订阅管理/预览页面、依赖更新及 ani-rss-desktop 支持，接受旧托盘、`--gui`、开机自启、系统通知及 EXE/DMG 打包的移除。
- 保留 OpenList 合集提示、原生下载与归档、MoviePilot STRM 队列、Emby 共用密钥、通知去重，以及现有 OpenList CI/ACR 发布流程。未恢复上游 `.github/workflows/build.yml`。
- TMDB `1.0.11` 对应发布仓库固定到 `c793937ec3d0d08df1a99518639014c2463b97c8`；不能继续沿用仅含 `1.0.10` 的旧固定地址。
- 首轮 193 项测试有 1 项失败，原因是旧测试仍要求已移除的 SYSTEM 通知注册。调整为校验当前支持的渠道，补充旧渠道读取/错误反馈与旧配置升级测试，并让完成通知回归包含启用的旧 SYSTEM 渠道；修订后定向 23 项、最终全量 195 项全部通过。

## 已通过

- 按上游 `pnpm-lock.yaml` 安装依赖：`npx --yes pnpm@12.15.0 install --frozen-lockfile`，锁文件未发生额外改写。
- `npm --prefix ani-rss-ui run build`：生产构建通过，保留播放器 CommonJS、大文件和构建插件耗时提示。
- Maven `package`：195 项测试，失败 0、错误 0、跳过 0；生成 `ani-rss-application/target/ani-rss.jar`。其中 `EpisodeImportServiceTest` 21 项、`MoviePilotStrmClientTest` 8 项、`OpenListRecoveryTest` 20 项、`OpenListCollectionOrganizerTest` 9 项、`OpenListUpstreamCompatibilityTest` 12 项、`EmbySharedApiKeyTest` 7 项通过，覆盖轮转、文件放行、失败重试、重启恢复、合集整理和配置兼容。
- 隔离启动打包后的 JAR，监听回环地址，使用临时配置、空订阅列表及本地模拟 OpenList/MP/Bangumi 服务。经 ego-browser 验证登录、合集步骤与 OpenList 提示、无种子时按钮禁用、Bangumi 搜索结果、订阅管理空态、STRM 连接成功/目录缺失/插件未就绪反馈、设置保存及刷新回显、Emby 共用密钥和旧通知类型显示。
- 合集弹窗桌面宽度 1254px、窄屏宽度 390px 均经截图检查；窄屏弹窗左右边界为 12px/378px，页面宽度 390px，无横向溢出。
- `git diff --check` 与已暂存改动的空白检查通过；没有未解决的合并冲突。浏览器任务和临时服务均在验证后关闭。

本地命令（首次获取新增依赖时去掉 `-o`）：

```sh
npm --prefix ani-rss-ui run build
mvn -o -B \
  -Daether.syncContext.named.factory=rwlock-local \
  -Dskip.installnodepnpm=true -Dskip.pnpm=true \
  '-DargLine=-javaagent:/Users/apple/.m2/repository/org/mockito/mockito-core/5.24.0/mockito-core-5.24.0.jar' \
  package
```

## 部署与回退边界

未进行真实 NAS、115、OpenList、MoviePilot 或 Emby 联调，未推送远程或触发 ACR。实际下载、云端归档和 STRM 请求由现有回归测试及本地 HTTP 模拟覆盖，浏览器检查未提交下载任务。

无新增环境变量、挂载调整或数据库迁移。升级前备份完整配置目录；旧桌面字段会在保存时移除。回退时停止新版，同时恢复旧镜像及升级前的配置目录，保留云端视频和 STRM。推送到 `main` 会启动现有检查及标签发布流程，应作为后续独立发布步骤。

# 上游自动同步验证

日期：2026-12-02。当前正式上游是 `v3.3.3`，该版本已同步，实际查询结束于无更新分支。

- `actionlint v1.7.12` 检查仓库的 GitHub Actions 工作流通过。
- `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s .github/scripts -p 'test_sync_upstream.py' -v` 的 4 项测试通过。临时 Git 仓库覆盖版本冲突及保留 fork CI、已有标签递增、校验候选提交、发布推送被拒绝时主分支不前进、AI 只进入草稿 PR，以及 PR 权限关闭后保留审查分支。
- 将真实上游 `22f98c03` 再次合入合并前的 fork `3b22e654`，规则自动处理三份 POM、更新说明及上游 CI。合集页面的业务冲突保留给审查。
- 在临时 Git 仓库创建基于真实 `v3.3.3` 的模拟新版，加载同一候选的 Git bundle 后构建。Maven 插件下载 Node 长时间无进展，改用本机 Node 26.14.0 和 pnpm 12.15.0 按锁文件离线安装，前端生产构建通过，Maven `package` 通过。后端 195 项测试全部通过，生成了可执行 JAR。

所有推送和 PR 写操作使用临时仓库或模拟接口。远程 GitHub Actions、AI 服务及 ACR 未联调。远程仓库当前关闭 Actions 创建 PR 的权限，且未配置 `LLM_*` 和 `BARK_URL`。启用、试运行和修复路径见 [上游同步说明](docs/upstream-sync.md)。

# OpenList 首次下载目录创建修复

日期：2026-12-02。

- 原因：归档检查只精确识别 `OpenList fs/list: object not found`，115 返回带 `failed get objs: failed get dir: failed to get obj:` 前缀的相同错误时，会提前中断下载并消耗失败重试次数。
- 修复：归档检查与旧任务恢复统一识别 `fs/list` 的目录缺失错误；新分集任务先显式创建目标目录，再创建暂存目录和提交离线下载，沿用合集的创建顺序。
- 新增 8 个参数化用例：3 种目录缺失响应覆盖中文番剧路径、目录创建顺序、离线提交与归档完成；5 种权限、挂载和网络错误继续作为读取失败处理。
- 修改前定向复现了两种带前缀错误和未先创建目标目录的问题；修复后以下 79 项测试全部通过，失败、错误和跳过均为 0。`git diff --check` 通过。

```sh
mvn -o -B \
  -Daether.syncContext.named.factory=rwlock-local \
  -Dskip.installnodepnpm=true -Dskip.pnpm=true \
  '-DargLine=-javaagent:/Users/apple/.m2/repository/org/mockito/mockito-core/5.24.0/mockito-core-5.24.0.jar' \
  -pl ani-rss-application -am \
  -Dtest=OpenListRecoveryTest,EpisodeImportServiceTest,OpenListCollectionOrganizerTest,OpenListTaskDeletionTest,OpenListUtilTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

验证使用模拟 OpenList API，未连接真实 115 或部署服务。无配置、环境变量或数据迁移变化；更新服务后，已耗尽重试的分集可在「分集管理」点击「重试本集」。

# OpenList 成功任务空暂存目录自动清理

日期：2026-12-02。

- 修复前复现了 4 项失败：3 种首次下载目录响应均在归档成功后直接返回、未清理空目录；清理失败后清除任务并重启，后台无法再找到待清理目录。
- 完成任务的暂存路径和重试时间独立保存在 `cache/openlist-tasks.json.staging.json`。任务删除或同 hash 任务替换前保留清理记录；没有下载任务时仍执行清理，重启后继续。现有完成任务从旧记录自动补建清理队列。
- 分集下载返回成功前立即尝试清理。仅处理已确认完成任务的 UUID 暂存目录，递归检查无文件才删除；非空目录、未完成任务和 API 读取失败均不会触发删除。清理失败不回退成功状态，不阻塞其他目录，至少间隔五分钟重试。
- Maven `package` 通过：209 项测试，失败 0、错误 0、跳过 0，生成 `ani-rss-application/target/ani-rss.jar`。前端未改动，沿用已有构建产物，跳过 Node 下载及 pnpm。
- 额外定向覆盖并发完成/轮询只删除一次、任务清除后跨重启清理、非空目录保留、重试间隔持久化、单目录接口失败隔离、历史任务迁移、已清理不重新入队和任务替换。

验证命令：

```sh
mvn -o -B \
  -Daether.syncContext.named.factory=rwlock-local \
  -Dskip.installnodepnpm=true -Dskip.pnpm=true \
  '-DargLine=-javaagent:/Users/apple/.m2/repository/org/mockito/mockito-core/5.24.0/mockito-core-5.24.0.jar' \
  package
```

未连接真实 115/OpenList，未推送或部署。升级无需修改配置或环境变量，备份配置目录时保留新增的清理记录文件。旧版已经清除任务记录的孤立目录无法恢复归属，不执行仅凭名称的全盘删除；确认任务结束且目录为空后需手动清理一次。回退可恢复旧 JAR/镜像及升级前的配置目录，云端归档文件不受影响；旧版不读取新增清理记录文件。

## 2026-12-14 同步上游 v4.0.2

- 从 main 的 cb3167c7 合并 f4416a80，保留本分支发布流程、OpenList 内置下载器和任务管理页面。下载路径由 DownloadPathResolver 统一解析，通知插件复用原有完成通知投递流程。
- Maven 下载 Node 无进展，停止该次构建。使用本机 Node 26.15.0，在 ani-rss-ui 执行 npx --yes pnpm@12.15.0 install --frozen-lockfile 和 npm run build，生产构建通过。
- 在 JDK 27 下使用 Mockito 5.24.0 javaagent 和 -Dnet.bytebuddy.experimental=true，执行 Maven package 时传入 -Dskip.installnodepnpm -Dskip.pnpm。共 241 项，240 通过，外部 Bangumi 手动测试跳过，失败和错误均为 0。
- 以临时配置和回环地址启动最终 JAR，版本 4.0.2，首页 HTTP 200 且包含应用挂载节点。未使用真实账号联调，未在线安装第三方插件。
