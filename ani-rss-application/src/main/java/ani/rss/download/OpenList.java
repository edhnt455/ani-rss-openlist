package ani.rss.download;

import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.config.OpenListConfig;
import ani.rss.entity.*;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.TorrentsStateEnum;
import ani.rss.enums.TorrentsTagEnum;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.OpenListUtil;
import ani.rss.util.other.TorrentUtil;
import ani.rss.util.other.TorrentMetadata;
import cn.hutool.core.thread.ThreadUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.ReUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.core.util.StrUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

@Slf4j
@Service
@RequiredArgsConstructor
public class OpenList implements BaseDownload {
    private static final Config CONFIG = ConfigUtil.CONFIG;
    private static final Map<String, Long> PENDING_CHECK_LOGS = new ConcurrentHashMap<>();

    private final OpenListUtil openListUtil = OpenListUtil.getInstance(new OpenListConfig() {
        @Override
        public String getServer() {
            return CONFIG.getDownloadToolHost();
        }

        @Override
        public String getApiKey() {
            return CONFIG.getDownloadToolPassword();
        }
    });
    private final OpenListTaskStore taskStore = new OpenListTaskStore(
            new File(ConfigUtil.getConfigDir(), "cache/openlist-tasks.json"));
    private final Set<String> deletingTasks = ConcurrentHashMap.newKeySet();

    @Override
    public Boolean login(Boolean test, Config config) {
        String host = config.getDownloadToolHost();
        String password = config.getDownloadToolPassword();
        if (StrUtil.isBlank(host) || StrUtil.isBlank(password)) {
            log.warn("OpenList 未配置完成");
            return false;
        }
        String downloadPath = config.getDownloadPathTemplate();
        Assert.notBlank(downloadPath, "未设置下载位置");
        String provider = config.getProvider();
        Assert.notBlank(provider, "请选择 Driver");
        try {
            return OpenListUtil.getInstance(host, password).test();
        } catch (Exception e) {
            String message = ExceptionUtils.getMessage(e);
            log.error("登录 OpenList 失败 {}", message);
        }
        return false;
    }


    @Override
    public synchronized List<TorrentsInfo> getTorrentsInfos() {
        List<TorrentsInfo> result = new ArrayList<>();
        for (OpenListTaskStore.Task task : taskStore.list()) {
            String taskId = task.getId();
            boolean completed = task.isCompleted();
            if (!completed && !managed(task)) {
                try {
                    completed = recoverTask(taskId);
                } catch (Exception e) {
                    log.warn("OpenList 目标文件检查失败 {}: {}", taskId, e.getMessage());
                }
            }
            if (!completed && !managed(task)) {
                try {
                    (task.getRemoteMissingUntil() > System.currentTimeMillis()
                            ? Optional.<OpenListTaskInfo>empty() : openListUtil.taskInfo(taskId)).ifPresent(info -> {
                        taskStore.progress(taskId, info);
                        var recorded = taskStore.get(taskId);
                        if (recorded == null) {
                            return;
                        }
                        if (!recorded.getCollectionFiles().isEmpty()) {
                            reconcileCollection(taskId, info);
                        } else if (info.getState() == OpenListTaskInfo.State.Succeeded) {
                            try {
                                finishTask(taskId, System.currentTimeMillis() + 60_000L);
                            } catch (Exception e) {
                                log.warn("OpenList 文件整理待重试 {}: {}", info.getId(), e.getMessage());
                            }
                        }
                    });
                } catch (OpenListUtil.TaskMissingException e) {
                    taskStore.remoteMissing(taskId);
                    log.warn("OpenList 远端任务已消失，暂停状态查询五分钟并保留文件核对: {} {}", taskId, task.getName());
                }
                var current = taskStore.get(taskId);
                if (current == null) {
                    continue;
                }
                if (!current.getCollectionFiles().isEmpty() && !current.isCompleted()
                        && !OpenListTaskInfo.State.Succeeded.name().equals(current.getState())
                        && System.currentTimeMillis() >= current.getSubmittedAt()
                        + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L) {
                    taskStore.failed(taskId, "合集下载超时");
                }
            }
            task = taskStore.get(taskId);
            if (task == null) {
                continue;
            }
            if (task.isCompleted()) {
                try {
                    new OpenListStagingCleaner(openListUtil, taskStore).cleanIfEmpty(taskId);
                } catch (Exception e) {
                    log.warn("OpenList 暂存目录清理待重试 {}: {}", taskId, e.getMessage());
                }
            }
            task = taskStore.get(task.getId());
            if (task == null) {
                continue;
            }
            long size = task.getSize();
            long completedBytes = task.isCompleted() ? size : size * task.getProgress() / 100;
            List<String> taskFiles = List.copyOf(task.getFiles());
            TorrentsInfo info = new TorrentsInfo()
                    .setOpenList(true)
                    .setManagedOpenListEpisode(managed(task))
                    .setId(task.getId()).setHash(task.getHash()).setName(task.getName())
                    .setStartTime(task.getSubmittedAt())
                    .setState(task.isCompleted() ? TorrentsStateEnum.stoppedUP
                            : OpenListTaskInfo.State.Failed.name().equals(task.getState())
                            ? TorrentsStateEnum.error : TorrentsStateEnum.downloading)
                    .setCategory(TorrentsTagEnum.ANI_RSS.getValue())
                    .setTagList(List.copyOf(task.getTags()))
                    .setSavePath(task.getSavePath())
                    .setCollectionNotification(OpenListCollectionNotifications.subject(task))
                    .setFilesSupplier(() -> taskFiles)
                    .progress(completedBytes, size);
            if (!task.isCompleted()) {
                info.setProgress((double) task.getProgress());
            }
            result.add(info);
        }
        return result;
    }

    /** Submit immediately; the regular task poller handles completion and restart recovery. */
    public synchronized void downloadCollection(String name, TorrentMetadata torrent, String savePath,
                                                List<Item> items, List<String> tags, Ani notificationSubject) {
        List<OpenListTaskStore.CollectionFile> entries = items.stream().map(item ->
                new OpenListTaskStore.CollectionFile().setSource(item.getTitle())
                        .setTarget(item.getReName()).setLength(item.getLength())).toList();
        OpenListCollectionOrganizer.validate(entries);
        Assert.notBlank(savePath, "未设置合集下载位置");
        savePath = ReUtil.replaceAll(savePath, "^[A-Za-z]:", "").replace('\\', '/');
        savePath = ReUtil.replaceAll(savePath, "/+$", "");
        if (savePath.isEmpty()) {
            savePath = "/";
        }
        String hash = torrent.getHash();
        Assert.isFalse(taskStore.list().stream().anyMatch(task -> hash.equals(task.getHash())),
                "OpenList 合集任务已存在，请先在下载列表中处理原任务");
        Assert.isTrue(openListUtil.mkdir(savePath), "OpenList 创建下载目录失败: {}", savePath);
        String stage = (savePath.equals("/") ? "" : savePath) + "/.ani-rss-openlist-" + UUID.randomUUID();
        Assert.isTrue(openListUtil.mkdir(stage), "OpenList 创建暂存目录失败: {}", stage);
        String tid = openListUtil.fsAddOfflineDownload(torrent.getMagnetUri(), stage, CONFIG.getProvider());
        taskStore.submitted(new OpenListTaskStore.Task().setId(tid).setHash(hash).setName(name)
                .setCollectionNotification(ObjectUtil.clone(notificationSubject))
                .setSavePath(savePath).setStagingPath(stage).setTags(new ArrayList<>(tags))
                .setCollectionFiles(entries).setSubmittedAt(System.currentTimeMillis()));
    }

    private void reconcileCollection(String id, OpenListTaskInfo info) {
        var task = taskStore.get(id);
        long deadline = task.getSubmittedAt() + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L;
        try {
            if (recoverTask(id)) return;
            if (info.getState() == OpenListTaskInfo.State.Succeeded) {
                // Transfer completion and cloud file visibility are separate stages.
                finishTask(id, System.currentTimeMillis() + 60_000L);
            } else if (System.currentTimeMillis() >= deadline) {
                taskStore.failed(id, "合集下载超时");
            } else if (List.of(OpenListTaskInfo.State.Error, OpenListTaskInfo.State.Failing,
                    OpenListTaskInfo.State.Failed).contains(info.getState())) {
                long limit = CONFIG.getOpenListDownloadRetryNumber();
                if (limit < 0 || task.getRetries() < limit) {
                    Assert.isTrue(openListUtil.taskRetry(id), "OpenList 合集重试失败: {}", id);
                    taskStore.retried(id);
                } else {
                    taskStore.failed(id, "合集离线下载失败，已达到重试次数: " + info.getError());
                }
            } else if (List.of(OpenListTaskInfo.State.Canceling, OpenListTaskInfo.State.Canceled)
                    .contains(info.getState())) {
                taskStore.failed(id, "合集任务已取消");
            }
        } catch (Exception e) {
            taskStore.failed(id, e.getMessage());
            log.warn("OpenList 合集整理待重试 {}: {}", id, e.getMessage());
        }
    }

    @Override
    public Boolean download(Ani ani, Item item, String savePath, File torrentFile) {
        return download(ani, item, savePath, torrentFile, null, false, false, 0);
    }

    public List<OpenListTaskStore.Task> episodeTasks(String savePath) {
        String path = cloudPath(savePath);
        return taskStore.list().stream()
                .filter(task -> task.getCollectionNotification() == null && task.getCollectionFiles().isEmpty())
                .filter(task -> cloudPath(task.getSavePath()).equals(path)).toList();
    }

    public long activeUnmanagedTasks() {
        return taskStore.list().stream().filter(task -> !managed(task) && !task.isCompleted())
                .filter(task -> !List.of("Failed", "Canceled", "Error").contains(task.getState())).count();
    }

    private boolean managed(OpenListTaskStore.Task task) {
        return Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled()) && task.isManagedEpisode();
    }

    public record EpisodeArchive(String path, List<OpenListFileInfo> videos, String problem) {}

    public EpisodeArchive checkEpisodeArchive(String savePath, Predicate<String> matches, OpenListTaskStore.Task task) {
        String path = cloudPath(task == null ? savePath : task.getSavePath());
        List<OpenListFileInfo> files;
        try {
            files = openListUtil.fsListChecked(path, true);
        } catch (IllegalStateException e) {
            if (cloudDirectoryMissing(e)) return new EpisodeArchive(path, List.of(), "OpenList 归档目录不存在");
            throw e;
        }
        if (task != null) {
            var expected = archivePlan(task);
            if (!expected.isEmpty()) {
                List<OpenListFileInfo> videos = new ArrayList<>();
                for (var entry : expected.entrySet()) {
                    String name = entry.getKey();
                    var found = files.stream().filter(file -> name.equals(file.getName())).toList();
                    if (found.isEmpty()) return new EpisodeArchive(path, List.of(), "缺少归档文件「" + name + "」");
                    if (found.size() > 1) return new EpisodeArchive(path, List.of(), "存在多份同名归档文件「" + name + "」");
                    OpenListFileInfo file = found.getFirst();
                    if (!Boolean.FALSE.equals(file.getIsDir())) {
                        return new EpisodeArchive(path, List.of(), "归档路径没有返回普通文件「" + name + "」");
                    }
                    if (file.getSize() == null || file.getSize() <= 0) {
                        return new EpisodeArchive(path, List.of(), "归档文件大小无效「" + name + "」：" + file.getSize());
                    }
                    if (entry.getValue() != null && !Objects.equals(entry.getValue(), file.getSize())) {
                        return new EpisodeArchive(path, List.of(), "归档文件大小不符「" + name + "」，预期 "
                                + entry.getValue() + " 字节，实际 " + file.getSize() + " 字节");
                    }
                    if (FileUtils.isVideoFormat(name)) videos.add(file.setPath(path));
                }
                return new EpisodeArchive(path, List.copyOf(videos), videos.isEmpty() ? "归档计划没有可用的视频文件" : null);
            }
            if (!task.isCompleted()) return new EpisodeArchive(path, List.of(), "下载任务尚未归档，且没有可核对的文件计划");
        }
        var videos = files.stream().filter(file -> Boolean.FALSE.equals(file.getIsDir()) && FileUtils.isVideoFormat(file.getName()))
                .filter(file -> matches.test(file.getName())).toList();
        var usable = videos.stream().filter(file -> file.getSize() != null && file.getSize() > 0)
                .map(file -> file.setPath(path)).toList();
        String problem = usable.isEmpty()
                ? videos.isEmpty() ? "未找到与本集匹配的视频" : "匹配的视频大小无效「" + videos.getFirst().getName() + "」"
                : null;
        return new EpisodeArchive(path, usable, problem);
    }

    public Optional<OpenListFileInfo> findRelocatedEpisodeVideo(String directory, Predicate<String> matches,
                                                               OpenListTaskStore.Task task) {
        if (!task.isCompleted()) return Optional.empty();
        var videos = archivePlan(task).entrySet().stream().filter(entry -> FileUtils.isVideoFormat(entry.getKey())).toList();
        if (videos.size() != 1) return Optional.empty();
        var expected = videos.getFirst();
        if (expected.getValue() == null || expected.getValue() <= 0) return Optional.empty();

        String path = cloudPath(directory);
        var candidates = cloudFiles(path).stream().filter(file -> Boolean.FALSE.equals(file.getIsDir()))
                .filter(file -> FileUtils.isVideoFormat(file.getName()) && expected.getValue().equals(file.getSize()))
                .filter(file -> expected.getKey().equals(file.getName()) || matches.test(file.getName())).toList();
        return candidates.size() == 1 ? Optional.of(candidates.getFirst().setPath(path)) : Optional.empty();
    }

    private static Map<String, Long> archivePlan(OpenListTaskStore.Task task) {
        var expected = new LinkedHashMap<String, Long>();
        task.getFiles().forEach(name -> expected.put(name, task.getFileSizes().get(name)));
        if (expected.isEmpty()) {
            task.getOrdinaryFiles().forEach(entry -> expected.put(entry.getTarget(), entry.getLength()));
        }
        return expected;
    }

    private List<OpenListFileInfo> cloudFiles(String path) {
        try {
            return openListUtil.fsListChecked(cloudPath(path), true);
        } catch (IllegalStateException e) {
            if (cloudDirectoryMissing(e)) return List.of();
            throw e;
        }
    }

    private static boolean cloudDirectoryMissing(IllegalStateException e) {
        return Objects.equals(e.getMessage(), "OpenList fs/list: object not found");
    }

    private static String cloudPath(String path) {
        return ReUtil.replaceAll(path.replace('\\', '/'), "^[A-Za-z]:", "").replaceFirst("(?<=.)/+$", "");
    }

    public boolean downloadEpisode(Ani ani, Item item, String savePath, File torrentFile,
                                   String existingId, boolean manualRetry, long deadline) {
        return download(ani, item, savePath, torrentFile, existingId, true, manualRetry, deadline);
    }

    private boolean download(Ani ani, Item item, String savePath, File torrentFile, String existingId,
                             boolean managed, boolean manualRetry, long episodeDeadline) {
        savePath = cloudPath(savePath);
        String reName = item.getReName();
        String path = savePath + "/.ani-rss-openlist-" + UUID.randomUUID();
        String tid = existingId;
        try {
            for (OpenListTaskStore.Task existing : managed ? episodeTasks(savePath) : taskStore.list()) {
                if (tid == null && torrentFile != null && FileUtil.mainName(torrentFile).equals(existing.getHash())) {
                    log.info("OpenList 任务已存在: {}", reName);
                    tid = existing.getId();
                    break;
                }
            }
            if (tid != null && managed) {
                taskStore.manageEpisode(tid);
                try {
                    if (recoverTask(tid)) return true;
                } catch (IllegalStateException e) {
                    if (!Objects.equals(e.getMessage(), "OpenList fs/list: object not found")) throw e;
                }
                if (manualRetry) {
                    try {
                        var remote = openListUtil.taskInfo(tid);
                        taskStore.resetEpisodeRetry(tid);
                        if (remote.isPresent() && List.of(OpenListTaskInfo.State.Canceled, OpenListTaskInfo.State.Error,
                                OpenListTaskInfo.State.Failing, OpenListTaskInfo.State.Failed).contains(remote.get().getState())) {
                            Assert.isTrue(retryDownload(tid), "OpenList 重试失败任务失败: {}", tid);
                        }
                    } catch (OpenListUtil.TaskMissingException e) {
                        var task = taskStore.get(tid);
                        if (task == null) throw new CancellationException("OpenList 下载任务已被删除");
                        if (torrentFile == null || !cloudFiles(task.getStagingPath()).isEmpty()) {
                            throw new IllegalStateException("OpenList 任务已不存在，暂存目录或种子需要确认后再重试");
                        }
                        taskStore.remove(tid);
                        tid = null;
                    }
                }
            }
            var existing = tid == null ? null : taskStore.get(tid);
            if (tid != null && existing == null) throw new CancellationException("OpenList 下载任务已被删除");
            List<OpenListTaskStore.CollectionFile> expected = List.of();
            if (torrentFile != null && (existing == null
                    || (existing.getOrdinaryFiles().isEmpty() && existing.getFiles().isEmpty()))) {
                expected = OpenListOrdinaryPlan.from(torrentFile,
                        name -> CONFIG.getRename() ? getFileReName(name, reName) : name);
                if (existing != null) taskStore.ordinaryFiles(tid, expected);
            }
            if (tid == null) {
                Assert.notNull(torrentFile, "找不到可用的种子文件");
                String magnet = TorrentUtil.getMagnet(torrentFile);
                Assert.isTrue(openListUtil.mkdir(path), "OpenList 创建暂存目录失败: {}", path);

                try {
                    tid = openListUtil.fsAddOfflineDownload(magnet, path, CONFIG.getProvider());
                    log.info("添加离线下载成功 {}", reName);
                } catch (Exception e) {
                    log.error("添加离线下载失败 {}", reName);
                    throw new IllegalStateException("添加离线下载失败 " + reName);
                }
                taskStore.submitted(new OpenListTaskStore.Task()
                        .setId(tid).setHash(FileUtil.mainName(torrentFile))
                        .setName(reName).setSavePath(savePath).setStagingPath(path)
                        .setTags(new ArrayList<>(newTags(ani, item))).setOrdinaryFiles(expected)
                        .setManagedEpisode(managed)
                        .setSubmittedAt(System.currentTimeMillis()));
            }

            // 记录开始时间
            long deadline = managed ? episodeDeadline : System.currentTimeMillis()
                    + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L;

            // 重试次数
            long retry = taskStore.get(tid).getRetries();
            while (true) {
                if (managed && Thread.currentThread().isInterrupted()) {
                    throw new CancellationException("Ani-RSS 正在停止，重启后继续处理");
                }
                var current = taskStore.get(tid);
                if (current == null || deletingTasks.contains(tid)) {
                    throw new CancellationException("OpenList 下载任务已被删除");
                }
                try {
                    if (current.isCompleted() || recoverTask(tid)) return true;
                } catch (Exception e) {
                    log.warn("OpenList 文件核对待重试 {}: {}", tid, e.getMessage());
                    if (System.currentTimeMillis() >= deadline) return downloadFailed(tid);
                    ThreadUtil.sleep(2000);
                    continue;
                }
                // Managed subscriptions persist and bound retries in EpisodeImportService.
                Long openListDownloadRetryNumber = managed ? 0L : CONFIG.getOpenListDownloadRetryNumber();

                if (System.currentTimeMillis() >= deadline) {
                    // 超过下载超时限制
                    log.error("{} {} 分钟还未下载完成, 停止检测下载", reName, CONFIG.getOpenListDownloadTimeout());
                    taskStore.failed(tid, "下载超时");
                    return downloadFailed(tid);
                }

                if (current.getRemoteMissingUntil() > System.currentTimeMillis()) return downloadFailed(tid);
                Optional<OpenListTaskInfo> taskInfoOpt;
                try {
                    taskInfoOpt = openListUtil.taskInfo(tid);
                } catch (OpenListUtil.TaskMissingException e) {
                    taskStore.remoteMissing(tid);
                    log.warn("OpenList 远端任务已消失，保留任务及文件等待恢复: {}", tid);
                    return downloadFailed(tid);
                }

                if (taskInfoOpt.isEmpty()) {
                    if (new OpenListCompletionVerifier(openListUtil, taskStore).completeIfPresent(tid)) {
                        return true;
                    }
                    ThreadUtil.sleep(2000);
                    continue;
                }

                OpenListTaskInfo taskInfo = taskInfoOpt.get();
                taskStore.progress(tid, taskInfo);
                OpenListTaskInfo.State state = taskInfo.getState();
                String error = taskInfo.getError();

                // errored 重试
                if (
                        List.of(
                                OpenListTaskInfo.State.Error,
                                OpenListTaskInfo.State.Failing,
                                OpenListTaskInfo.State.Failed
                        ).contains(state)
                ) {
                    // 已到达最大重试次数 5 次, -1 不限制
                    if (openListDownloadRetryNumber > -1) {
                        if (retry >= openListDownloadRetryNumber) {
                            log.error("离线下载失败 {}", error);
                            taskStore.failed(tid, error);
                            return downloadFailed(tid);
                        }
                        retry++;
                        log.info("离线任务正在进行重试 {}, 当前重试次数 {}, 最大重试次数 {}", tid, retry, openListDownloadRetryNumber);
                    }
                    Assert.isTrue(retryDownload(tid), "OpenList 重试失败: {}", tid);
                    ThreadUtil.sleep(2000);
                    continue;
                }

                if (
                        List.of(
                                OpenListTaskInfo.State.Canceling,
                                OpenListTaskInfo.State.Canceled
                        ).contains(state)
                ) {
                    log.error("离线任务已被取消 {}", reName);
                    taskStore.failed(tid, "任务已取消");
                    return downloadFailed(tid);
                }

                // 成功
                if (state == OpenListTaskInfo.State.Succeeded) {
                    break;
                }
                ThreadUtil.sleep(2000);
            }

            boolean finished = finishTask(tid, deadline);
            return finished || downloadFailed(tid);
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            downloadFailed(tid);
            if (tid != null) {
                taskStore.failed(tid, e.getMessage());
            }
            if (managed && tid == null) throw new IllegalStateException(e.getMessage(), e);
            log.error(e.getMessage(), e);
        }
        return false;
    }

    private boolean downloadFailed(String tid) {
        if (tid != null && (deletingTasks.contains(tid) || taskStore.get(tid) == null)) {
            throw new CancellationException("OpenList 下载任务已被删除");
        }
        return false;
    }

    private synchronized boolean recoverTask(String id) {
        var task = taskStore.get(id);
        if (task == null || deletingTasks.contains(id)) return false;
        if (task.isCompleted()) return true;
        if (new OpenListCompletionVerifier(openListUtil, taskStore).completeIfPresent(id)) return true;
        if (task.getCollectionFiles().isEmpty() && task.getOrdinaryFiles().isEmpty() && task.getFiles().isEmpty()) {
            // Older tasks can recover their source plan from the original cached torrent.
            final var recorded = task;
            File root = new File(ConfigUtil.getConfigDir(), "torrents");
            if (root.isDirectory()) {
                try (var files = java.nio.file.Files.walk(root.toPath())) {
                    var cached = files.filter(path -> path.getFileName().toString().equals(recorded.getHash() + ".torrent"))
                            .findFirst();
                    if (cached.isPresent() && TorrentMetadata.from(cached.get().toFile()).getHash().equals(task.getHash())) {
                        var expected = OpenListOrdinaryPlan.from(cached.get().toFile(),
                                name -> CONFIG.getRename() ? getFileReName(name, recorded.getName()) : name);
                        taskStore.ordinaryFiles(id, expected);
                    }
                } catch (Exception e) {
                    log.warn("OpenList 历史任务文件计划读取失败 {}: {}", id, e.getMessage());
                }
            }
        }
        task = taskStore.get(id);
        if (OpenListCollectionOrganizer.entries(task).isEmpty()) return false;
        if (!task.isCollectionPlanned()) {
            var staged = openListUtil.findFiles(task.getStagingPath());
            var entries = OpenListCollectionOrganizer.entries(task);
            boolean repaired = false;
            for (var entry : entries) {
                String decoded = TorrentMetadata.decodeFilename(entry.getSource());
                if (decoded.equals(entry.getSource())) continue;
                var probe = new OpenListTaskStore.Task().setStagingPath(task.getStagingPath())
                        .setOrdinaryFiles(List.of(new OpenListTaskStore.CollectionFile()
                                .setSource(decoded).setTarget(entry.getTarget()).setLength(entry.getLength())));
                var original = new OpenListTaskStore.Task().setStagingPath(task.getStagingPath())
                        .setOrdinaryFiles(List.of(entry));
                if (OpenListOrdinaryPlan.matches(original, entry, staged) == 0 && OpenListOrdinaryPlan.ready(probe, staged)) {
                    String oldBase = entry.getSource().substring(entry.getSource().lastIndexOf('/') + 1);
                    if (entry.getTarget().equals(oldBase)) entry.setTarget(decoded.substring(decoded.lastIndexOf('/') + 1));
                    entry.setSource(decoded);
                    repaired = true;
                }
            }
            if (repaired) {
                OpenListCollectionOrganizer.validate(entries);
                taskStore.sourceNames(id, entries);
                task = taskStore.get(id);
                log.info("OpenList 已恢复旧任务 UTF-8 源文件名计划: {} {}", id, task.getName());
            }
            if (!OpenListOrdinaryPlan.ready(task, staged)) {
                long now = System.currentTimeMillis();
                if (now - PENDING_CHECK_LOGS.getOrDefault(id, 0L) >= 300_000L) {
                    PENDING_CHECK_LOGS.put(id, now);
                    log.warn("OpenList 文件核对未通过 task={} title={} stage={} expected={} actual={}",
                            id, task.getName(), task.getStagingPath(),
                            entries.stream().map(e -> e.getSource() + " (" + e.getLength() + ")").limit(20).toList(),
                            staged.stream().map(f -> f.getName() + " (" + f.getSize() + ")").limit(20).toList());
                }
                return false;
            }
        }
        return finishTask(id, System.currentTimeMillis() + 60_000L);
    }

    private synchronized boolean retryDownload(String tid) {
        downloadFailed(tid);
        if (recoverTask(tid)) return true;
        boolean retried = openListUtil.taskRetry(tid);
        if (retried) taskStore.retried(tid);
        return retried;
    }

    private synchronized Boolean finishTask(String tid, long deadline) {
        OpenListTaskStore.Task task = taskStore.get(tid);
        if (task == null) {
            return false;
        }
        if (task.isCompleted()) {
            return true;
        }
        if (new OpenListCompletionVerifier(openListUtil, taskStore).completeIfPresent(tid)) {
            return true;
        }
        if (!OpenListCollectionOrganizer.entries(task).isEmpty()) {
            return new OpenListCollectionOrganizer(openListUtil, taskStore).finish(tid, deadline);
        }
        if (task.getFiles().isEmpty()) {
            throw new IllegalStateException("OpenList 缺少种子文件计划，不能确认完整性: " + tid);
        }
        String savePath = task.getSavePath();
        String path = task.getStagingPath();
        String reName = task.getName();
        Set<String> presentBefore = new HashSet<>(openListUtil.fsListChecked(savePath, true)
                .stream().map(OpenListFileInfo::getName).toList());
            List<OpenListFileInfo> openListFileInfos;
            Optional<OpenListFileInfo> videoFileOpt;
            do {
                openListFileInfos = openListUtil.findFiles(path);
                videoFileOpt = openListFileInfos.stream()
                        .filter(file -> FileUtils.isVideoFormat(file.getName())).findFirst();
                // A planned task may have moved its video before Ani-RSS restarted.
                if (videoFileOpt.isPresent() || !task.getFiles().isEmpty()) {
                    break;
                }
                // Offline download may succeed before the transfer task exposes the file.
                ThreadUtil.sleep(2000);
            } while (System.currentTimeMillis() < deadline);
            if (videoFileOpt.isEmpty() && task.getFiles().isEmpty()) {
                throw new IllegalStateException("OpenList 离线任务完成但未找到视频: " + path);
            }
            List<OpenListFileInfo> selected = new ArrayList<>();
            if (task.getFiles().isEmpty()) {
                selected.add(videoFileOpt.orElseThrow());
                selected.addAll(openListFileInfos.stream()
                        .filter(file -> FileUtils.isSubtitleFormat(file.getName())).toList());
            } else {
                selected.addAll(openListFileInfos.stream()
                        .filter(file -> {
                            String target = CONFIG.getRename()
                                    ? getFileReName(file.getName(), reName) : file.getName();
                            return task.getFiles().contains(target) && !presentBefore.contains(target);
                        }).toList());
            }
            Map<String, List<String>> moves = new LinkedHashMap<>();
            List<String> names = new ArrayList<>(task.getFiles());
            long size = task.getFiles().isEmpty() ? 0 : task.getSize();
            Map<String, Long> fileSizes = new LinkedHashMap<>(task.getFileSizes());
            for (OpenListFileInfo file : selected) {
                String newName = CONFIG.getRename()
                        ? getFileReName(file.getName(), reName) : file.getName();
                Assert.isFalse(presentBefore.contains(newName) ||
                                (task.getFiles().isEmpty() && names.contains(newName)),
                        "OpenList 目标文件已存在: {}", newName);
                if (!file.getName().equals(newName)) {
                    Assert.isTrue(openListUtil.fsBatchRename(List.of(Map.of(
                            "src_name", file.getName(), "new_name", newName)), file.getPath()),
                            "OpenList 重命名失败: {}", file.getName());
                }
                moves.computeIfAbsent(file.getPath(), ignored -> new ArrayList<>()).add(newName);
                if (task.getFiles().isEmpty()) {
                    names.add(newName);
                    size += file.getSize() == null ? 0 : file.getSize();
                    fileSizes.put(newName, file.getSize());
                }
            }
            if (task.getFiles().isEmpty()) {
                taskStore.planned(tid, names, size, fileSizes);
            }
            for (Map.Entry<String, List<String>> move : moves.entrySet()) {
                openListUtil.fsMoveAndWait(move.getKey(), savePath, move.getValue(), deadline);
            }
            while (System.currentTimeMillis() < deadline) {
                if (new OpenListCompletionVerifier(openListUtil, taskStore).completeIfPresent(tid)) {
                    try {
                        new OpenListStagingCleaner(openListUtil, taskStore).cleanIfEmpty(tid);
                    } catch (Exception e) {
                        log.warn("OpenList 暂存目录清理待重试 {}: {}", tid, e.getMessage());
                    }
                    return true;
                }
                ThreadUtil.sleep(2000);
            }
            throw new IllegalStateException("OpenList 移动后未能确认文件: " + names);
    }

    @Override
    public synchronized Boolean delete(TorrentsInfo torrentsInfo, Boolean deleteFiles) {
        if (!deleteFiles) {
            String id = torrentsInfo.getId();
            deletingTasks.add(id);
            try {
                return new OpenListTaskDeletion(openListUtil, taskStore).delete(id);
            } finally {
                deletingTasks.remove(id);
            }
        }
        OpenListTaskStore.Task task = taskStore.get(torrentsInfo.getId());
        if (task == null) {
            return false;
        }
        if (!task.isCompleted() && !openListUtil.taskCancel(task.getId())) {
            return false;
        }
        if (deleteFiles) {
            List<String> present = openListUtil.fsListChecked(task.getSavePath(), true)
                    .stream().map(OpenListFileInfo::getName).toList();
            List<String> owned = task.getFiles().stream().filter(present::contains).toList();
            if (!owned.isEmpty() && !openListUtil.fsRemove(task.getSavePath(), owned)) {
                return false;
            }
            if (!task.isCompleted() || !task.getCollectionFiles().isEmpty()) {
                String stageName = task.getStagingPath().substring(task.getStagingPath().lastIndexOf('/') + 1);
                if (present.contains(stageName)
                        && !openListUtil.fsRemove(task.getSavePath(), List.of(stageName))) {
                    return false;
                }
            }
        }
        if (!openListUtil.taskDelete(task.getId())) {
            return false;
        }
        taskStore.remove(task.getId());
        return true;
    }

    @Override
    public Boolean rename(TorrentsInfo torrentsInfo) {
        OpenListTaskStore.Task task = taskStore.get(torrentsInfo.getId());
        return task != null && task.isCompleted();
    }

    @Override
    public Boolean addTags(TorrentsInfo torrentsInfo, String tags) {
        OpenListTaskStore.Task task = taskStore.get(torrentsInfo.getId());
        if (task == null || StrUtil.isBlank(tags)) {
            return false;
        }
        boolean added = false;
        for (String tag : tags.split(",")) {
            if (StrUtil.isNotBlank(tag)) {
                added |= taskStore.addTag(task.getId(), tag.trim());
            }
        }
        return added;
    }

    @Override
    public void updateTrackers(Set<String> trackers) {
        // The OpenList provider owns the transfer and exposes no global tracker setting.
        if (!trackers.isEmpty()) {
            log.debug("OpenList Driver 不支持全局 Tracker 配置");
        }
    }

    @Override
    public void setSavePath(TorrentsInfo torrentsInfo, String path) {
        OpenListTaskStore.Task task = taskStore.get(torrentsInfo.getId());
        if (task == null || !task.isCompleted()) {
            throw new IllegalStateException("OpenList 任务尚未完成，无法移动: " + torrentsInfo.getName());
        }
        path = ReUtil.replaceAll(path, "^[A-Za-z]:", "").replace('\\', '/');
        if (path.equals(task.getSavePath())) {
            return;
        }
        Assert.isTrue(openListUtil.mkdir(path), "OpenList 创建目标目录失败: {}", path);
        long deadline = System.currentTimeMillis()
                + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L;
        openListUtil.fsMoveAndWait(task.getSavePath(), path, task.getFiles(), deadline);
        while (System.currentTimeMillis() < deadline) {
            Set<String> present = new HashSet<>(openListUtil.fsListChecked(path, true)
                    .stream().map(OpenListFileInfo::getName).toList());
            if (present.containsAll(task.getFiles())) {
                taskStore.moved(task.getId(), path);
                return;
            }
            ThreadUtil.sleep(2000);
        }
        throw new IllegalStateException("OpenList 移动后未能确认目标文件: " + task.getFiles());
    }


}
