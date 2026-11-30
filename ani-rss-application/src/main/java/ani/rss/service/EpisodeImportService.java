package ani.rss.service;

import ani.rss.download.OpenList;
import ani.rss.download.OpenListTaskStore;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.EmbyViews;
import ani.rss.entity.Item;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.ItemsUtil;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.TorrentUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static ani.rss.service.EpisodeImportStore.*;

@Slf4j
@Service
public class EpisodeImportService {
    private static final Config CONFIG = ConfigUtil.CONFIG;
    private final EpisodeImportStore store;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<String> working = ConcurrentHashMap.newKeySet();
    private int activeDownloads;
    private final OpenList openList;
    private final DownloadService downloadService;

    @Autowired
    public EpisodeImportService(OpenList openList, @Lazy DownloadService downloadService) {
        this(openList, downloadService, new EpisodeImportStore(new File(ConfigUtil.getConfigDir(), EpisodeImportStore.FILE)));
    }

    EpisodeImportService(OpenList openList, DownloadService downloadService, EpisodeImportStore store) {
        this.openList = openList;
        this.downloadService = downloadService;
        this.store = store;
    }

    public record Row(double episode, String name, String status, String detail, String strm,
                      boolean current, boolean overdue, long waitingSince, Integer progress) {}

    public record View(boolean openList, boolean enabled, List<Row> rows) {}

    public static boolean usesOpenList() {
        return "OpenList".equals(CONFIG.getDownloadToolType());
    }

    public static boolean enabled(Ani ani) {
        return usesOpenList() && Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled()) && !Boolean.TRUE.equals(ani.getOva());
    }

    public View view(Ani ani) {
        if (!usesOpenList()) return new View(false, false, List.of());
        List<Episode> episodes = list(ani);
        Episode current = head(ani, episodes);
        var tasks = openList.episodeTasks(downloadService.getDownloadPath(ani));
        List<Row> rows = new ArrayList<>();
        for (Episode episode : episodes) {
            var task = findTask(episode, tasks);
            Integer progress = task == null ? null : task.getProgress();
            rows.add(new Row(episode.key().number(), episode.item().getReName(), episode.status().name(),
                    excluded(ani, episode) ? "订阅设置已排除本集" : episode.detail(),
                    episode.strm(), episode == current, episode.overdue(), episode.waitingSince(), progress));
        }
        for (var task : tasks) {
            if (episodes.stream().anyMatch(episode -> matchesTask(episode, task))) continue;
            String status = task.isCompleted() ? Status.ARCHIVED.name()
                    : "Failed".equals(task.getState()) ? Status.FAILED.name() : Status.DOWNLOADING.name();
            rows.add(new Row(0, task.getName(), status, task.getError(), null, false, false, 0, task.getProgress()));
        }
        return new View(true, enabled(ani), rows);
    }

    public List<EmbyViews> test(Config config) {
        EpisodeImportProbe.strmRoot(config);
        return EpisodeImportProbe.libraries(config);
    }

    public void discover(Ani ani) {
        if (!enabled(ani)) return;
        String path = downloadService.getDownloadPath(ani);
        List<Item> items = ItemsUtil.getItems(ani);
        ItemsUtil.omit(ani, items);
        ItemsUtil.procrastinating(ani, items);
        var unique = new LinkedHashMap<Double, Item>();
        for (Item item : items) {
            if (item.getEpisode() < 0 || ani.getNotDownload().contains(item.getEpisode())) continue;
            if (Boolean.TRUE.equals(ani.getDownloadNew()) && !latest(item, items.getLast())) continue;
            unique.merge(item.getEpisode(), item, (old, candidate) ->
                    Boolean.TRUE.equals(candidate.getMaster()) ? candidate : old);
        }
        // The RSS feed can drop older episodes. Keep the queued source until it has been processed.
        store.discover(ani.getId(), ani.getSeason(), path, List.copyOf(unique.values()));
        wake(ani, false);
    }

    private static boolean latest(Item item, Item last) {
        return item.getPubDate() != null && last.getPubDate() != null
                ? cn.hutool.core.date.DateUtil.isSameDay(item.getPubDate(), last.getPubDate()) : item == last;
    }

    public void check(Ani ani, Double retryEpisode) {
        if (!enabled(ani)) throw new IllegalArgumentException("请先启用 OpenList 入库跟踪");
        if (retryEpisode != null) requestRetry(ani, retryEpisode);
        wake(ani, true);
    }

    void requestRetry(Ani ani, double episode) {
        Episode current = head(ani, list(ani));
        if (current == null || current.key().number() != episode || current.status() != Status.FAILED) {
            throw new IllegalArgumentException("这集当前不需要重试，请刷新状态");
        }
        if (!Boolean.TRUE.equals(ani.getEnable())) throw new IllegalArgumentException("请先启用订阅");
        store.update(current.key(), row -> row.status() == Status.FAILED
                ? row.progress(Status.QUEUED, 0, row.waitingSince(), row.overdue(), true,
                row.taskId(), row.strm(), null) : row);
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 60_000)
    public void poll() {
        if (!usesOpenList() || !Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled())) return;
        for (Ani ani : AniUtil.ANI_LIST) {
            if (enabled(ani) && !list(ani).isEmpty()) wake(ani, false);
        }
    }

    public boolean archiveRecorded(String taskId) {
        return store.archiveRecorded(taskId);
    }

    public void describe(TorrentsInfo task) {
        if (!task.isOpenList() || !Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled())) return;
        Episode row = store.byTask(task.getId());
        if (row != null) task.setEpisodeImportStatus(row.status().name()).setEpisodeImportDetail(row.detail());
    }

    @PreDestroy
    public void stop() {
        workers.shutdownNow();
    }

    private void wake(Ani ani, boolean loadIfEmpty) {
        if (!working.add(ani.getId())) return;
        workers.execute(() -> {
            try {
                if (loadIfEmpty && list(ani).isEmpty()) discover(ani);
                process(ani);
            } catch (Exception e) {
                log.error("OpenList 分集处理失败 {}", ani.getTitle(), e);
            } finally {
                working.remove(ani.getId());
            }
        });
    }

    void process(Ani ani) {
        sendPending(ani);
        while (enabled(ani) && AniUtil.ANI_LIST.contains(ani)) {
            var episodes = list(ani);
            Episode row = head(ani, episodes);
            if (row == null) {
                if (!episodes.isEmpty()) updateSubscription(ani);
                return;
            }
            if (row.status() == Status.FAILED) return;
            boolean keepGoing = advance(ani, row);
            sendPending(ani);
            if (!keepGoing) return;
        }
    }

    private boolean advance(Ani ani, Episode row) {
        var tasks = openList.episodeTasks(row.savePath());
        var task = findTask(row, tasks);
        // Finish any download already submitted before evaluating the import gate.
        if (row.status() == Status.DOWNLOADING && task != null && !task.isCompleted()) {
            return download(ani, row, task);
        }

        EpisodeImportProbe.Strm strm;
        try {
            strm = EpisodeImportProbe.findStrm(CONFIG, ani, row.key().number());
        } catch (Exception e) {
            return blocked(row, task, "无法读取 STRM 目录，请检查挂载和权限");
        }
        if (strm.relativePath() != null) {
            return checkEmby(ani, row, task, strm.relativePath());
        }
        if (strm.problem() != null) return blocked(row, task, strm.problem());

        if (row.waitingSince() > 0) {
            waiting(row, task, null, "等待 MoviePilot 生成本集 STRM", row.archived());
            return false;
        }
        try {
            boolean archived = openList.hasArchivedEpisode(row.savePath(),
                    name -> EpisodeImportProbe.archiveMatches(name, ani, row.item()), task);
            if (archived) {
                waiting(row, task, null, "等待 MoviePilot 生成本集 STRM", true);
                return false;
            }
            if (task != null && task.isCompleted()) {
                fail(row, task, "OpenList 已归档的文件未通过核对，请检查目标目录");
                return false;
            }
        } catch (Exception e) {
            log.warn("OpenList 无法核对归档 {} {}", ani.getId(), row.key().number(), e);
            return blocked(row, task, "暂时无法核对 OpenList 归档，请检查云盘路径和连接");
        }
        if (task != null && row.status() == Status.QUEUED && !row.manualRetry()
                && "Failed".equals(task.getState())) {
            fail(row, task, reason(task, "OpenList 下载或归档失败"));
            return false;
        }
        if (row.status() == Status.DOWNLOADING && task == null && row.taskId() != null && !row.manualRetry()) {
            fail(row, null, "下载任务已被删除，请核对文件后重试");
            return false;
        }
        if (!Boolean.TRUE.equals(ani.getEnable()) || !eligible(row.item())) return false;
        return download(ani, row, task);
    }

    private boolean checkEmby(Ani ani, Episode row, OpenListTaskStore.Task task, String strm) {
        boolean imported;
        String detail = "Emby 尚未识别到对应条目，请检查媒体库扫描、STRM 根目录和季集编号";
        try {
            imported = EpisodeImportProbe.imported(CONFIG, ani, row.key().number(), strm);
        } catch (Exception e) {
            log.warn("Emby 无法核对入库 {} {}: {}", ani.getId(), row.key().number(), e.getClass().getSimpleName());
            imported = false;
            detail = "暂时无法核对 Emby，请检查地址、密钥和媒体库设置";
        }
        if (!imported) {
            waiting(row, task, strm, detail, task != null && task.isCompleted());
            return false;
        }
        boolean historical = row.startedAt() == 0 && row.waitingSince() == 0;
        store.update(row.key(), old -> {
            var next = old.progress(Status.IMPORTED, old.startedAt(), old.waitingSince(), false,
                    false, taskId(old, task), strm, null);
            return historical ? next : notify(next, "import", NotificationStatusEnum.EMBY_IMPORTED,
                    old.item().getReName() + " 已入库 Emby");
        });
        updateSubscription(ani);
        return true;
    }

    private void updateSubscription(Ani ani) {
        var episodes = list(ani);
        int count = (int) episodes.stream().filter(row -> row.status() == Status.IMPORTED)
                .filter(row -> row.key().number() % 1 == 0).count();
        if (count != ani.getCurrentEpisodeNumber()) {
            ani.setCurrentEpisodeNumber(count);
            AniUtil.sync();
        }
        if (head(ani, episodes) == null && Boolean.TRUE.equals(CONFIG.getAutoDisabled())
                && Boolean.TRUE.equals(ani.getEnable()) && ani.getTotalEpisodeNumber() > 0
                && count >= ani.getTotalEpisodeNumber()) {
            ani.setEnable(false);
            AniUtil.sync();
            NotificationUtil.send(CONFIG, ani, ani.getTitle() + " 订阅已完结", NotificationStatusEnum.COMPLETED);
        }
    }

    private boolean blocked(Episode row, OpenListTaskStore.Task task, String detail) {
        if (row.waitingSince() > 0 || task != null && task.isCompleted()) {
            waiting(row, task, null, detail, row.archived() || task != null && task.isCompleted());
        } else {
            store.update(row.key(), old -> old.progress(old.status(), old.startedAt(), old.waitingSince(),
                    old.overdue(), old.manualRetry(), taskId(old, task), old.strm(), detail));
        }
        return false;
    }

    private void waiting(Episode row, OpenListTaskStore.Task task, String strm, String detail, boolean archived) {
        long now = System.currentTimeMillis();
        store.update(row.key(), old -> {
            long since = old.waitingSince() != 0 ? old.waitingSince()
                    : old.startedAt() > 0 && task != null && task.getArchivedAt() > 0 ? task.getArchivedAt() : now;
            int minutes = Math.max(1, CONFIG.getOpenListImportTimeoutMinutes());
            boolean overdue = now - since >= minutes * 60_000L;
            Status status = strm != null ? Status.STRM_READY : archived ? Status.ARCHIVED : Status.VERIFYING;
            var next = old.progress(status, old.startedAt(),
                    since, overdue || old.overdue(), false, taskId(old, task), strm, detail);
            if (archived) next = next.verifiedArchive();
            if (overdue && !old.overdue()) {
                return notify(next, "timeout", NotificationStatusEnum.ERROR,
                        old.item().getReName() + " 等待入库超过 " + minutes + " 分钟 · " + detail);
            }
            return next;
        });
    }

    private boolean download(Ani ani, Episode row, OpenListTaskStore.Task task) {
        if (!Boolean.TRUE.equals(ani.getEnable())) return false;
        if (!TaskService.LOOP.get() && !row.manualRetry()) {
            return blocked(row, task, "Ani-RSS 后台任务已暂停，启动后继续处理");
        }
        if (!reserveDownload(task)) return false;
        try {
            return runDownload(ani, row, task);
        } finally {
            releaseDownload();
        }
    }

    private synchronized boolean reserveDownload(OpenListTaskStore.Task task) {
        int limit = CONFIG.getDownloadCount();
        if (task == null && limit > 0 && activeDownloads + openList.activeUnmanagedTasks() >= limit) return false;
        activeDownloads++;
        return true;
    }

    private synchronized void releaseDownload() {
        activeDownloads--;
    }

    private boolean runDownload(Ani ani, Episode row, OpenListTaskStore.Task task) {
        long started = row.startedAt() > 0 ? row.startedAt() : System.currentTimeMillis();
        long deadline = started + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L;
        if (row.status() != Status.DOWNLOADING) {
            store.update(row.key(), old -> old.progress(Status.DOWNLOADING, started, old.waitingSince(),
                    old.overdue(), old.manualRetry(), taskId(old, task), old.strm(), null));
            ani.setLastDownloadTime(started);
            AniUtil.sync();
            if (task == null) NotificationUtil.send(CONFIG, ani, row.item().getReName() + " 开始下载",
                    NotificationStatusEnum.DOWNLOAD_START);
        }
        String error = "下载或归档失败，请检查 OpenList 任务";
        int retries = Math.max(1, CONFIG.getDownloadRetry());
        var existing = task;
        for (int i = 0; i < retries; i++) {
            try {
                File file = TorrentUtil.getTorrent(ani, row.item());
                if (!file.isFile() && (existing == null || row.manualRetry())) file = TorrentUtil.saveTorrent(ani, row.item());
                if (existing == null && !file.isFile()) {
                    error = "种子文件获取失败";
                    continue;
                }
                if (openList.downloadEpisode(ani, row.item(), row.savePath(), file.isFile() ? file : null,
                        existing == null ? null : existing.getId(), row.manualRetry(), deadline)) {
                    waiting(row, findTask(row, openList.episodeTasks(row.savePath())), null,
                            "等待 MoviePilot 生成本集 STRM", true);
                    return true;
                }
                existing = findTask(row, openList.episodeTasks(row.savePath()));
                if (existing != null) {
                    error = reason(existing, error);
                    break;
                }
            } catch (CancellationException e) {
                error = "下载任务已被删除，请核对文件后重试";
                break;
            } catch (Exception e) {
                log.warn("OpenList 分集下载失败 {} {}", ani.getId(), row.key().number(), e);
                error = Objects.toString(e.getMessage(), error);
                existing = findTask(row, openList.episodeTasks(row.savePath()));
                if (existing != null) break;
            }
        }
        if (Thread.currentThread().isInterrupted()) return false;
        fail(row, existing, error);
        return false;
    }

    private static boolean eligible(Item item) {
        return item.getPubDate() == null || item.getPubDate().getTime()
                + Math.max(0, CONFIG.getDelayedDownload()) * 60_000L <= System.currentTimeMillis();
    }

    private void fail(Episode row, OpenListTaskStore.Task task, String reason) {
        store.update(row.key(), old -> {
            var next = old.progress(Status.FAILED, old.startedAt(), old.waitingSince(), old.overdue(),
                    false, taskId(old, task), old.strm(), reason);
            return notify(next, "failed-" + System.currentTimeMillis(), NotificationStatusEnum.ERROR,
                    old.item().getReName() + " 处理失败 · " + reason);
        });
    }

    private static Episode notify(Episode episode, String event, NotificationStatusEnum status, String text) {
        Key key = episode.key();
        return episode.notice(new Notice("emby-import:" + key.subscription() + ":" + key.season() + ":"
                + key.number() + ":" + event, status, text));
    }

    private void sendPending(Ani ani) {
        for (Episode episode : list(ani)) {
            for (Notice notice : episode.notices()) {
                try {
                    NotificationUtil.sendTracked(CONFIG, ani, notice.text(), notice.id(), notice.status(), () -> {
                        store.update(episode.key(), old -> old.withNotices(old.notices().stream()
                                .filter(it -> !it.id().equals(notice.id())).toList()));
                        return true;
                    });
                } catch (RuntimeException e) {
                    log.warn("入库通知等待重试 {}", notice.id(), e);
                }
            }
        }
    }

    private List<Episode> list(Ani ani) {
        return store.list(ani.getId(), ani.getSeason());
    }

    private static Episode head(Ani ani, List<Episode> episodes) {
        return episodes.stream().filter(row -> row.status() != Status.IMPORTED)
                .filter(row -> !excluded(ani, row))
                .min(Comparator.comparing((Episode row) -> row.status() == Status.QUEUED && !row.manualRetry())
                        .thenComparingDouble(row -> row.key().number())).orElse(null);
    }

    private static boolean excluded(Ani ani, Episode row) {
        return row.status() == Status.QUEUED && !row.manualRetry() && row.taskId() == null
                && ani.getNotDownload().contains(row.key().number());
    }

    private static OpenListTaskStore.Task findTask(Episode row, List<OpenListTaskStore.Task> tasks) {
        return tasks.stream().filter(task -> matchesTask(row, task))
                .max(Comparator.comparing((OpenListTaskStore.Task task) -> Objects.equals(row.taskId(), task.getId()))
                        .thenComparing(OpenListTaskStore.Task::isCompleted)
                        .thenComparingLong(OpenListTaskStore.Task::getSubmittedAt)).orElse(null);
    }

    private static boolean matchesTask(Episode row, OpenListTaskStore.Task task) {
        return Objects.equals(row.taskId(), task.getId())
                || task.getHash() != null && task.getHash().equalsIgnoreCase(row.item().getInfoHash())
                || task.getName() != null && task.getName().equalsIgnoreCase(row.item().getReName());
    }

    private static String reason(OpenListTaskStore.Task task, String fallback) {
        return task.getError() == null || task.getError().isBlank() ? fallback : task.getError();
    }

    private static String taskId(Episode row, OpenListTaskStore.Task task) {
        return task == null ? row.taskId() : task.getId();
    }
}
