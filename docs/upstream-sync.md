# 上游自动同步

当前功能已暂停。`edhnt455/ani-rss-openlist` 的 `Sync ANI-RSS upstream` 已在 GitHub 禁用，配置中的定时触发已移除，仅保留手动入口和实现供以后恢复。以下记录工作流恢复后的行为和操作方式。

工作流检查 GitHub 最新正式 Release。`.github/upstream-release.txt` 记录已同步的上游标签。上游没有更新时结束检查。发现新版本时解析标签对应的提交，以合并提交保留两边的历史。

自动处理的范围包括三份 POM 的项目版本、发布说明和 `.github` 配置。POM 在统一版本后仍有冲突时进入人工审查。发布版本至少与当前 fork 和上游版本一样高，已有 `release-v<版本>` 标签时递增补丁号，验证开始前写入三份 POM 和发布文档。

干净的候选提交在只读任务中执行 `mvn -B clean package`，包含前端构建和全部后端测试。通过后复核远程 `main` 和发布标签，一次推送候选提交与 ACR 标签。如果 `main` 前进或标签被其他发布占用，重新运行以验证新的候选。Actions 自带令牌推送 `main` 不会触发另一个 Actions 工作流，因此同步任务直接推送标签。[GitHub 触发规则](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow#triggering-a-workflow-from-a-workflow)

## 启用和试运行

1. 需要恢复时，将当前配置纳入远程 `main`，在仓库 **Actions → Sync ANI-RSS upstream** 重新启用工作流。当前配置仅支持手动运行，如需定时检查，须重新添加 `schedule`。
2. 点击 **Run workflow**，选择 `main`，保留默认的 `dry_run`。它会检查最新版本、试合并、测试和打包，并在 Actions 摘要显示结果。发现冲突可下载 `upstream-conflict-*`。试运行不调用 AI，不创建分支或标签。
3. 要让 Action 创建待审 PR，在 **Settings → Actions → General → Workflow permissions** 启用 **Allow GitHub Actions to create and approve pull requests**。目前仓库此项为关闭。同步任务只使用创建草稿 PR 的权限。开启通过后，同步任务可从上次已经推送的审查分支补建 PR。[GitHub 仓库设置说明](https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/enabling-features-for-your-repository/managing-github-actions-settings-for-a-repository#preventing-github-actions-from-creating-or-approving-pull-requests)

将同步配置首次推送到 `main` 也会触发原有 `OpenList check`。如果当前版本已发布，该流程会按既有规则尝试递增补丁号。自动合并仍使用 ACR 的 `release-v$version` 标签规则，镜像是否构建成功以 ACR 的构建日志为准。

## AI 修复和 Bark

AI 修复沿用 WonderBox 的三个仓库 Secret 名称 `LLM_BASE_URL`、`LLM_API_KEY`、`LLM_MODEL`。`LLM_BASE_URL` 指向 HTTPS 的 OpenAI 兼容接口，例如以 `/v1` 结尾的地址。Action 只在遇到业务冲突或构建测试失败时发送相关源码片段和日志，最多请求一个受限修复。AI 可以修订已变更或冲突中的应用源码及 POM，CI 和测试文件由维护者处理。

修复后生成 `sync/upstream-v<版本>` 草稿 PR，并把复测结果放进 PR。测试失败也可以交付草稿及日志供审查。没配置 AI 或无法整理出完整修复时，Git 冲突保留为 Actions 报告，干净但构建失败的候选会继续走草稿 PR。PR 创建权限关闭时，已有的候选分支会保留，便于手动创建 PR 或开启权限后重跑。人工合并请使用 **Create a merge commit**，保留上游提交的祖先关系。

可选 `BARK_URL` 可沿用 WonderBox 的 Bark POST 地址。发布标签已推送、创建草稿 PR 或同步出错时会通知并附运行链接。检查到无新版时只写 Actions 摘要。

## 暂停与回退

可在 Actions 页面禁用 `Sync ANI-RSS upstream` 暂停整个同步工作流，当前已禁用。遇到需要人工处理的版本，先查看对应运行日志和 PR，再决定如何修正。已经发布的镜像按 [Docker 发布说明](../docker/README.md) 查看标签，实例回退时使用上一已验证镜像及升级前的完整配置备份。保留已经发布的 Git 标签便于追溯。
