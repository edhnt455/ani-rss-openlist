package ani.rss.service;

import ani.rss.download.OpenList;
import ani.rss.download.OpenListTaskStore;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.TorrentsStateEnum;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.ItemsUtil;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.util.ObjectUtil;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static ani.rss.service.EpisodeImportStore.*;

@Slf4j
@Service
public class EpisodeImportService {
    static final int MAX_ATTEMPTS = 4; // Initial attempt plus three retries, persisted across restarts.
    private static final Config CONFIG = ConfigUtil.CONFIG;
    private final EpisodeImportStore store;
    private final OpenList openList;
    private final DownloadService downloadService;
    private final MoviePilotStrmClient moviePilot;
    private final ExecutorService workers = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentHashMap<Key, FutureTask<Void>> generation = new ConcurrentHashMap<>();
    private final AtomicBoolean scheduled = new AtomicBoolean();
    private final ReentrantLock coordinator = new ReentrantLock();
    private volatile Key active;
    private String lastConfigProblem;

    @Autowired
    public EpisodeImportService(OpenList openList, @Lazy DownloadService downloadService, MoviePilotStrmClient moviePilot) {
        this(openList, downloadService, new EpisodeImportStore(new File(ConfigUtil.getConfigDir(), EpisodeImportStore.FILE)), moviePilot);
    }

    EpisodeImportService(OpenList openList, DownloadService downloadService, EpisodeImportStore store,
                         MoviePilotStrmClient moviePilot) {
        this.openList = openList;
        this.downloadService = downloadService;
        this.store = store;
        this.moviePilot = moviePilot;
    }

    public record Row(double episode, String name, String status, String detail, String strm,
                      boolean current, boolean overdue, long waitingSince, Integer progress) {}
    public record View(boolean openList, boolean enabled, List<Row> rows) {}
    private record Selection(Ani ani, Episode episode) {}

    public static boolean usesOpenList() {
        return "OpenList".equals(CONFIG.getDownloadToolType());
    }

    public static boolean enabled(Ani ani) {
        return usesOpenList() && Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled()) && !Boolean.TRUE.equals(ani.getOva());
    }

    public View view(Ani ani) {
        if (!usesOpenList()) return new View(false, false, List.of());
        var tasks = openList.episodeTasks(downloadService.getDownloadPath(ani));
        List<Episode> episodes = list(ani);
        List<Row> rows = new ArrayList<>();
        String problem = enabled(ani) ? configProblem() : null;
        for (Episode episode : episodes) {
            var task = findTask(episode, tasks);
            rows.add(new Row(episode.key().number(), episode.item().getReName(), episode.status().name(),
                    excluded(ani, episode) ? "订阅设置已排除本集"
                            : problem != null && !completed(episode) ? problem : episode.detail(), episode.strm(),
                    episode.key().equals(active), episode.overdue(), episode.waitingSince(), task == null ? null : task.getProgress()));
        }
        for (var task : tasks) {
            if (episodes.stream().anyMatch(episode -> matchesTask(episode, task))) continue;
            String status = task.isCompleted() ? Status.ARCHIVED.name()
                    : "Failed".equals(task.getState()) ? Status.FAILED.name() : Status.DOWNLOADING.name();
            rows.add(new Row(0, task.getName(), status, task.getError(), null, false, false, 0, task.getProgress()));
        }
        return new View(true, enabled(ani), rows);
    }

    public void test(Config config) { moviePilot.test(config); }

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
            unique.merge(item.getEpisode(), item, (old, candidate) -> Boolean.TRUE.equals(candidate.getMaster()) ? candidate : old);
        }
        store.discover(ani.getId(), ani.getSeason(), path, List.copyOf(unique.values()));
        wake();
    }

    private static boolean latest(Item item, Item last) {
        return item.getPubDate() != null && last.getPubDate() != null
                ? cn.hutool.core.date.DateUtil.isSameDay(item.getPubDate(), last.getPubDate()) : item == last;
    }

    public void check(Ani ani, Double retryEpisode) {
        if (!enabled(ani)) throw new IllegalArgumentException("请先启用 OpenList STRM 自动生成");
        MoviePilotStrmClient.validate(CONFIG);
        if (retryEpisode != null) requestRetry(ani, retryEpisode);
        if (list(ani).isEmpty()) discover(ani);
        wake();
    }

    void requestRetry(Ani ani, double episode) {
        var key = new Key(ani.getId(), ani.getSeason(), episode);
        Episode row = store.get(key);
        if (row == null || row.status() != Status.FAILED) throw new IllegalArgumentException("这集当前不需要重试，请刷新状态");
        if (!Boolean.TRUE.equals(ani.getEnable())) throw new IllegalArgumentException("请先启用订阅");
        var request = generation.remove(key);
        if (request != null) request.cancel(true);
        store.update(key, old -> old.status() == Status.FAILED ? old.retry() : old);
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 2000)
    public void poll() {
        if (usesOpenList() && Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled())) wake();
    }

    public boolean archiveRecorded(String taskId) { return store.archiveRecorded(taskId); }

    public void describe(TorrentsInfo task) {
        if (!task.isOpenList() || !Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled())) return;
        Episode row = store.byTask(task.getId());
        if (row != null) {
            task.setEpisodeImportStatus(row.status().name()).setEpisodeImportDetail(row.detail());
            task.setState(completed(row) ? TorrentsStateEnum.stoppedUP
                    : row.status() == Status.FAILED ? TorrentsStateEnum.error : TorrentsStateEnum.downloading);
            if (completed(row)) task.setProgress(100.0);
        }
    }

    @PreDestroy
    public void stop() {
        workers.shutdownNow();
        requests.shutdownNow();
    }

    private void wake() {
        if (workers.isShutdown() || !scheduled.compareAndSet(false, true)) return;
        workers.execute(() -> {
            try { process(); }
            catch (Exception e) { log.error("OpenList STRM 队列处理失败 ({})", e.getClass().getSimpleName()); }
            finally { scheduled.set(false); }
        });
    }

    // One coordinator owns the complete download-to-STRM interval, including polling gaps.
    void process() {
        if (!coordinator.tryLock()) return;
        try {
            if (!usesOpenList() || !Boolean.TRUE.equals(CONFIG.getOpenListImportEnabled())) return;
            for (Ani ani : AniUtil.ANI_LIST) {
                if (enabled(ani)) { sendPending(ani); updateSubscription(ani); }
            }
            String problem = configProblem();
            if (problem != null) {
                if (!problem.equals(lastConfigProblem)) log.warn("STRM 订阅队列等待配置: {}", problem);
                lastConfigProblem = problem;
                return;
            }
            lastConfigProblem = null;
            for (int i = 0; i < 100 && !Thread.currentThread().isInterrupted(); i++) {
                Selection next = next();
                if (next == null) { active = null; return; }
                Episode row = next.episode();
                if (row.turn() == 0) row = store.startTurn(row.key());
                active = row.key();
                boolean keepGoing;
                try {
                    keepGoing = advance(next.ani(), row);
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) return;
                    keepGoing = stageFailure(store.get(row.key()), null, "暂时无法处理任务，请检查 OpenList 和 MoviePilot 连接");
                }
                sendPending(next.ani());
                if (!keepGoing) return;
            }
        } finally { coordinator.unlock(); }
    }

    private Selection next() {
        List<Selection> choices = new ArrayList<>();
        for (Ani ani : AniUtil.ANI_LIST) {
            if (!enabled(ani) || !Boolean.TRUE.equals(ani.getEnable())) continue;
            Episode row = head(ani, list(ani));
            if (row != null && (inProgress(row) || eligible(row.item()))) choices.add(new Selection(ani, row));
        }
        var resumed = choices.stream().filter(choice -> inProgress(choice.episode()))
                .min(Comparator.comparingLong(choice -> choice.episode().turn()));
        if (resumed.isPresent()) return resumed.get();
        String last = store.lastSubscription();
        List<String> order = AniUtil.ANI_LIST.stream().map(Ani::getId).toList();
        int cursor = order.indexOf(last);
        for (int i = 1; i <= order.size(); i++) {
            String id = order.get((cursor + i) % order.size());
            for (Selection choice : choices) {
                if (choice.ani().getId().equals(id) && (TaskService.LOOP.get() || choice.episode().manualRetry())) return choice;
            }
        }
        return null;
    }

    private static boolean inProgress(Episode row) {
        return row.turn() > 0 || row.status() != Status.QUEUED || row.startedAt() > 0 || row.downloadAttempts() > 0;
    }

    private static String configProblem() {
        try { MoviePilotStrmClient.validate(CONFIG); return null; }
        catch (IllegalArgumentException e) { return e.getMessage(); }
    }

    private boolean advance(Ani ani, Episode row) {
        var task = findTask(row, openList.episodeTasks(row.savePath()));
        if (row.status() == Status.DOWNLOADING && task != null && !task.isCompleted()) return download(ani, row, task);
        try {
            if (row.strm() != null && Files.isRegularFile(MoviePilotStrmClient.strmPath(CONFIG, row.strm()))) {
                return complete(ani, row, task, row.strm());
            }
            var strm = EpisodeImportProbe.findStrm(CONFIG, ani, row.key().number());
            if (strm.relativePath() != null) return complete(ani, row, task, strm.relativePath());
            if (strm.problem() != null) return stageFailure(row, task, strm.problem());
        } catch (Exception e) {
            return stageFailure(row, task, "无法读取 STRM 目录，请检查挂载和权限");
        }
        if (row.archived() && row.strmAttempts() > 0) return generate(ani, row, task);
        try {
            var files = openList.archivedEpisodeFiles(row.savePath(),
                    name -> EpisodeImportProbe.archiveMatches(name, ani, row.item()), task);
            if (!files.isEmpty()) {
                store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), old.waitingSince(),
                        false, old.manualRetry(), taskId(old, task), old.strm(), null).verifiedArchive());
                return generate(ani, store.get(row.key()), task);
            }
            if (row.archived() || task != null && task.isCompleted()) {
                return stageFailure(row, task, "云盘归档文件未通过核对，请检查目标目录");
            }
        } catch (Exception e) {
            return stageFailure(row, task, "暂时无法核对 OpenList 归档，请检查云盘路径和连接");
        }
        if (row.status() == Status.DOWNLOADING && task == null && row.taskId() != null && !row.manualRetry()) {
            return fail(row, null, "下载任务已被删除，请核对文件后重试");
        }
        return download(ani, row, task);
    }

    private boolean complete(Ani ani, Episode row, OpenListTaskStore.Task task, String strm) {
        boolean historical = row.startedAt() == 0 && row.waitingSince() == 0 && row.strmAttempts() == 0 && !row.manualRetry();
        store.update(row.key(), old -> {
            var next = old.progress(Status.STRM_READY, old.startedAt(), old.waitingSince(), false,
                    false, taskId(old, task), strm, null);
            return historical ? next : notify(next, "strm", NotificationStatusEnum.STRM_GENERATED,
                    old.item().getReName() + " STRM 已生成");
        });
        var request = generation.get(row.key());
        if (request != null && request.isDone()) {
            if (requestFailed(request)) log.warn("STRM 已存在，MoviePilot 后台处理未完成，请检查插件日志: {}", row.item().getReName());
            generation.remove(row.key(), request);
        }
        updateSubscription(ani);
        return true;
    }

    private boolean generate(Ani ani, Episode row, OpenListTaskStore.Task task) {
        long now = System.currentTimeMillis();
        FutureTask<Void> previous = generation.get(row.key());
        boolean expired = row.attemptStartedAt() > 0 && now - row.attemptStartedAt()
                >= MoviePilotStrmClient.timeoutMinutes(CONFIG) * 60_000L;
        boolean rejected = previous != null && requestFailed(previous);
        if (row.strmAttempts() > 0 && row.status() == Status.GENERATING && !expired && !rejected) return false;
        if (row.strmAttempts() > 0 && now - row.attemptStartedAt() < 5000) return false;
        if (previous != null && !previous.isDone()) previous.cancel(true);
        if (row.strmAttempts() >= MAX_ATTEMPTS) return fail(row, task, "STRM 生成失败或超时，已重试 3 次");
        if (!TaskService.LOOP.get() && !row.manualRetry()) return false;
        try {
            var files = openList.archivedEpisodeFiles(row.savePath(),
                    name -> EpisodeImportProbe.archiveMatches(name, ani, row.item()), task);
            var plan = MoviePilotStrmClient.plan(CONFIG, files);
            Episode attempt = store.update(row.key(), old -> old.generationAttempt(now, plan.strms().getFirst()));
            Config snapshot = ObjectUtil.clone(CONFIG);
            FutureTask<Void> request = new FutureTask<>(() -> { moviePilot.generate(snapshot, plan); return null; }) {
                @Override protected void done() {
                    Episode current = store.get(row.key());
                    if (current != null && (completed(current) || current.status() == Status.FAILED)) {
                        if (requestFailed(this) && !isCancelled()) log.warn("MoviePilot 后台处理未完成，请检查插件日志: {}", row.item().getReName());
                        generation.remove(row.key(), this);
                    }
                }
            };
            generation.put(attempt.key(), request);
            requests.execute(request);
            return false;
        } catch (Exception e) {
            return stageFailure(row, task, "无法请求 MoviePilot，请检查接口配置和云盘文件路径");
        }
    }

    private static boolean requestFailed(FutureTask<Void> request) {
        if (!request.isDone()) return false;
        try { request.get(); return false; }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (Exception e) { return true; }
    }

    private boolean download(Ani ani, Episode row, OpenListTaskStore.Task task) {
        if (!TaskService.LOOP.get() && !row.manualRetry()) return false;
        if (task == null && CONFIG.getDownloadCount() > 0 && openList.activeUnmanagedTasks() >= CONFIG.getDownloadCount()) return false;
        Episode attempt = row;
        if (row.status() != Status.DOWNLOADING || row.startedAt() == 0) {
            if (row.downloadAttempts() >= MAX_ATTEMPTS) return fail(row, task, "下载失败，已重试 3 次");
            attempt = store.update(row.key(), old -> old.downloadAttempt(System.currentTimeMillis()));
            ani.setLastDownloadTime(attempt.startedAt());
            AniUtil.sync();
            if (row.downloadAttempts() == 0 && task == null) NotificationUtil.send(CONFIG, ani,
                    row.item().getReName() + " 开始下载", NotificationStatusEnum.DOWNLOAD_START);
        }
        long deadline = attempt.startedAt() + Math.max(1, CONFIG.getOpenListDownloadTimeout()) * 60_000L;
        try {
            File file = TorrentUtil.getTorrent(ani, row.item());
            if (!file.isFile() && (task == null || attempt.manualRetry())) file = TorrentUtil.saveTorrent(ani, row.item());
            if (task == null && !file.isFile()) return downloadFailure(attempt, task, "种子文件获取失败");
            boolean ok = openList.downloadEpisode(ani, row.item(), row.savePath(), file.isFile() ? file : null,
                    task == null ? null : task.getId(), attempt.manualRetry() || attempt.downloadAttempts() > 1, deadline);
            var current = findTask(row, openList.episodeTasks(row.savePath()));
            if (ok) {
                store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), System.currentTimeMillis(),
                        false, old.manualRetry(), taskId(old, current), null, "等待生成 STRM").verifiedArchive());
                return true;
            }
            return downloadFailure(attempt, current, current == null ? "下载或归档失败" : reason(current, "下载或归档失败"));
        } catch (CancellationException e) {
            if (Thread.currentThread().isInterrupted()) return false;
            return fail(attempt, task, "下载任务已被删除或取消，请核对文件后重试");
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) return false;
            return downloadFailure(attempt, findTask(row, openList.episodeTasks(row.savePath())), "下载或归档失败，请检查 OpenList");
        }
    }

    private boolean downloadFailure(Episode row, OpenListTaskStore.Task task, String reason) {
        if (row.downloadAttempts() >= MAX_ATTEMPTS) return fail(row, task, reason + " · 已重试 3 次");
        store.update(row.key(), old -> old.progress(Status.QUEUED, 0, old.waitingSince(), false,
                old.manualRetry(), taskId(old, task), old.strm(), reason + " · 等待重试"));
        return false;
    }

    private boolean stageFailure(Episode row, OpenListTaskStore.Task task, String reason) {
        Episode attempt = store.update(row.key(), old -> old.archived()
                ? old.generationAttempt(System.currentTimeMillis(), old.strm()) : old.downloadAttempt(System.currentTimeMillis()));
        if (!attempt.archived()) return downloadFailure(attempt, task, reason);
        if (attempt.strmAttempts() >= MAX_ATTEMPTS) return fail(attempt, task, reason + " · 已重试 3 次");
        store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), old.waitingSince(), false,
                old.manualRetry(), taskId(old, task), old.strm(), reason + " · 等待重试"));
        return false;
    }

    private boolean fail(Episode row, OpenListTaskStore.Task task, String reason) {
        store.update(row.key(), old -> notify(old.progress(Status.FAILED, old.startedAt(), old.waitingSince(),
                        false, false, taskId(old, task), old.strm(), reason), "failed-" + old.turn(),
                NotificationStatusEnum.ERROR, old.item().getReName() + " 处理失败 · " + reason));
        return true;
    }

    private void updateSubscription(Ani ani) {
        var episodes = list(ani);
        int count = (int) episodes.stream().filter(EpisodeImportStore::completed)
                .filter(row -> row.key().number() % 1 == 0).count();
        if (count != ani.getCurrentEpisodeNumber()) { ani.setCurrentEpisodeNumber(count); AniUtil.sync(); }
        if (!episodes.isEmpty() && episodes.stream().allMatch(EpisodeImportStore::completed)
                && Boolean.TRUE.equals(CONFIG.getAutoDisabled()) && Boolean.TRUE.equals(ani.getEnable())
                && ani.getTotalEpisodeNumber() > 0 && count >= ani.getTotalEpisodeNumber()) {
            ani.setEnable(false);
            AniUtil.sync();
            NotificationUtil.send(CONFIG, ani, ani.getTitle() + " 订阅已完结", NotificationStatusEnum.COMPLETED);
        }
    }

    private static boolean eligible(Item item) {
        return item.getPubDate() == null || item.getPubDate().getTime()
                + Math.max(0, CONFIG.getDelayedDownload()) * 60_000L <= System.currentTimeMillis();
    }

    private static Episode notify(Episode episode, String event, NotificationStatusEnum status, String text) {
        Key key = episode.key();
        return episode.notice(new Notice("strm:" + key.subscription() + ":" + key.season() + ":"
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
                } catch (RuntimeException e) { log.warn("STRM 通知等待重试 {}", notice.id()); }
            }
        }
    }

    private List<Episode> list(Ani ani) { return store.list(ani.getId(), ani.getSeason()); }

    private static Episode head(Ani ani, List<Episode> episodes) {
        return episodes.stream().filter(row -> !completed(row) && row.status() != Status.FAILED)
                .filter(row -> !excluded(ani, row)).min(Comparator.comparing((Episode row) -> !inProgress(row))
                        .thenComparingDouble(row -> row.key().number())).orElse(null);
    }

    private static boolean excluded(Ani ani, Episode row) {
        return row.status() == Status.QUEUED && !row.manualRetry() && row.taskId() == null
                && row.downloadAttempts() == 0 && ani.getNotDownload().contains(row.key().number());
    }

    private static OpenListTaskStore.Task findTask(Episode row, List<OpenListTaskStore.Task> tasks) {
        return tasks.stream().filter(task -> matchesTask(row, task)).max(Comparator.comparing(
                (OpenListTaskStore.Task task) -> Objects.equals(row.taskId(), task.getId()))
                .thenComparing(OpenListTaskStore.Task::isCompleted).thenComparingLong(OpenListTaskStore.Task::getSubmittedAt)).orElse(null);
    }

    private static boolean matchesTask(Episode row, OpenListTaskStore.Task task) {
        return Objects.equals(row.taskId(), task.getId())
                || task.getHash() != null && task.getHash().equalsIgnoreCase(row.item().getInfoHash())
                || task.getName() != null && task.getName().equalsIgnoreCase(row.item().getReName());
    }

    private static String reason(OpenListTaskStore.Task task, String fallback) {
        return task.getError() == null || task.getError().isBlank() ? fallback : task.getError();
    }

    private static String taskId(Episode row, OpenListTaskStore.Task task) { return task == null ? row.taskId() : task.getId(); }
}
