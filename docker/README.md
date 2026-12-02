# 阿里云镜像发布

阿里云容器镜像服务（ACR）个人版从 GitHub 源码构建 linux/amd64 Temurin 镜像，方式和 [mdcz](https://github.com/edhnt455/mdcz) 相同：工作流不登录阿里云，只推送标签，由 ACR 自动构建。

ACR 使用仓库根目录的 `Dockerfile`。它在镜像内执行 `mvn package -DskipTests`，再打进 Temurin 运行时。

## 控制台（只需配置一次）

1. 在阿里云 ACR 个人版打开命名空间 `skyhook-image` 下的 `ani-rss-openlist` 仓库，代码源关联 `edhnt455/ani-rss-openlist`。仓库还没有时按这个名称创建，并打开「代码变更自动构建镜像」。
2. 在「构建」页面保留以下设置：

   | 设置 | 值 |
   | --- | --- |
   | 代码变更自动构建镜像 | 开启 |
   | 海外机器构建 | 开启。构建要拉取 Maven、Node、GitHub 上的依赖，以及 Docker Hub 上的 Temurin 基础镜像 |
   | 不使用缓存 | 关闭 |

3. 添加这条标签规则：

   | 设置 | 值 |
   | --- | --- |
   | 类型 | Tag |
   | Branch/Tag | `release-v$version` |
   | 构建上下文目录 | `/` |
   | Dockerfile 文件名 | `Dockerfile` |
   | 镜像版本 | `$version` |

个人版单次构建限时 30 分钟，产物是构建机的 linux/amd64。这条规则不生成 `latest`，部署时使用具体版本。GitHub Actions 里的 `ALIYUN_USERNAME`、`ALIYUN_PASSWORD` 不用配置。

## 每次发布如何触发

推送更新到 `main` 时，`OpenList check` 自动运行，先跑 OpenList 测试，再执行 `mvn package -DskipTests`。都通过后，工作流推送 `release-v<pom 版本>`。该标签已经指向其他提交时，把补丁号加一，提交 `pom.xml` 里的新版本，再推送新标签。已发布标签保持不动。当前代码版本 `3.3.4`，发布时生成标签 `release-v3.3.4` 和镜像 `registry.cn-hangzhou.aliyuncs.com/skyhook-image/ani-rss-openlist:3.3.4`。

`main` 已经前进到更新的提交时，这次运行跳过发布标签。工作流回推版本提交时，GitHub 会阻止它递归触发检查。同一提交再次通过时，标签不变，ACR 不会因此重跑。需要重跑时，在 ACR 控制台对该规则点「立即构建」。

在阿里云「构建日志」查看状态，成功后在「镜像版本」确认标签。

GitHub Actions 自动同步上游时，会先验证合并候选，再一起推送 `main` 和同一提交的 `release-v<版本>` 标签。候选使用与上游一致或更高的版本号，标签占用时在验证前递增补丁号。两项引用都更新成功后，ACR 按相同的标签规则开始构建。AI 修复走待审 PR，人工合并后由现有 `OpenList check` 处理发布。见 [上游同步说明](../docs/upstream-sync.md)。
