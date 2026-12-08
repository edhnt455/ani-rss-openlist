package ani.rss.service;

import ani.rss.commons.ExceptionUtils;
import ani.rss.download.OpenList;
import ani.rss.download.OpenListTaskStore;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.service.MoviePilotStrmClient.TransferHistory;
import ani.rss.service.MoviePilotStrmClient.UnsupportedHistory;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.TorrentsStateEnum;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.ItemsUtil;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.TorrentMetadata;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import wushuo.tmdb.api.entity.Tmdb;
import wushuo.tmdb.api.enums.TmdbTypeEnum;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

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
    private final ConcurrentHashMap<Key, FutureTask<Void>> historyJobs = new ConcurrentHashMap<>();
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
                      boolean current, boolean overdue, long waitingSince, Integer progress, String history) {}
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
            String detail = excluded(ani, episode) ? "订阅设置已排除本集"
                    : problem != null && !completed(episode) ? problem : episode.detail();
            if ((detail == null || detail.isBlank()) && episode.historyError() != null
                    && !"recorded".equals(episode.history())) {
                detail = episode.historyError();
            }
            rows.add(new Row(episode.key().number(), episode.item().getReName(), episode.status().name(),
                    detail, episode.strm(), episode.key().equals(active), episode.overdue(), episode.waitingSince(),
                    task == null ? null : task.getProgress(), episode.history()));
        }
        for (var task : tasks) {
            if (episodes.stream().anyMatch(episode -> matchesTask(episode, task))) continue;
            String status = task.isCompleted() ? Status.ARCHIVED.name()
                    : "Failed".equals(task.getState()) ? Status.FAILED.name() : Status.DOWNLOADING.name();
            rows.add(new Row(0, task.getName(), status, task.getError(), null, false, false, 0, task.getProgress(), null));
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
        if (row == null || (row.status() != Status.FAILED && !"exhausted".equals(row.history()))) {
            throw new IllegalArgumentException("这集当前不需要重试，请刷新状态");
        }
        if (!Boolean.TRUE.equals(ani.getEnable())) throw new IllegalArgumentException("请先启用订阅");
        var request = generation.remove(key);
        if (request != null) request.cancel(true);
        var pendingHistory = historyJobs.remove(key);
        if (pendingHistory != null) pendingHistory.cancel(true);
        if (row.status() == Status.FAILED) store.update(key, old -> old.status() == Status.FAILED ? old.retry() : old);
        else store.update(key, old -> "exhausted".equals(old.history()) ? old.retryHistory() : old);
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
        awaitStopped(workers);
        awaitStopped(requests);
    }

    private static void awaitStopped(ExecutorService executor) {
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) log.warn("OpenList STRM 后台任务停止超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void wake() {
        if (workers.isShutdown() || !scheduled.compareAndSet(false, true)) return;
        workers.execute(() -> {
            try { process(); }
            catch (Exception e) { log.error("OpenList STRM 队列处理失败 · {}", failureDetail(e)); }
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
                if (next == null) { active = null; schedulePendingHistory(); return; }
                Episode row = next.episode();
                if (row.turn() == 0) row = store.startTurn(row.key());
                active = row.key();
                boolean keepGoing;
                try {
                    keepGoing = advance(next.ani(), row);
                } catch (Exception e) {
                    if (Thread.currentThread().isInterrupted()) return;
                    Episode current = store.get(row.key());
                    if (current == null || completed(current) || current.status() == Status.FAILED) {
                        log.error("OpenList 分集状态已保存，后续处理失败 episode={} reason={}", row.item().getReName(), failureDetail(e));
                        keepGoing = true;
                    } else {
                        keepGoing = stageFailure(next.ani(), current, null, "分集处理异常 · " + failureDetail(e));
                    }
                }
                sendPending(next.ani());
                if (!keepGoing) { schedulePendingHistory(); return; }
            }
            schedulePendingHistory();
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
        String currentPath = downloadService.getDownloadPath(ani);
        boolean pathChanged = pathChanged(row, currentPath);
        var tasks = openList.episodeTasks(row.savePath());
        var running = findTask(row, tasks.stream().filter(OpenListTaskStore.Task::inFlight).toList());
        if (running != null && row.status() != Status.GENERATING
                && (row.status() == Status.DOWNLOADING || pathChanged && row.downloadAttempts() < MAX_ATTEMPTS)) {
            return download(ani, row, running, !pathChanged);
        }
        if (pathChanged && row.status() != Status.GENERATING) {
            row = store.update(row.key(), old -> old.switchDownloadPath(currentPath));
            tasks = openList.episodeTasks(row.savePath());
            running = findTask(row, tasks.stream().filter(OpenListTaskStore.Task::inFlight).toList());
        }
        String currentId = row.taskId();
        var task = tasks.stream().filter(it -> Objects.equals(currentId, it.getId())).findFirst().orElse(null);
        EpisodeImportProbe.Strm strm;
        try {
            strm = row.strm() != null && Files.isRegularFile(MoviePilotStrmClient.strmPath(CONFIG, row.strm()))
                    ? new EpisodeImportProbe.Strm(row.strm(), null)
                    : EpisodeImportProbe.findStrm(CONFIG, ani, row.key().number());
        } catch (Exception e) {
            if (row.status() == Status.GENERATING) return finishGeneration(row, task, pathChanged);
            return stageFailure(ani, row, task, "读取 STRM 目录失败 · " + failureDetail(e));
        }
        if (strm.relativePath() != null) return complete(ani, row, findTask(row, tasks), strm.relativePath());
        if (row.status() == Status.GENERATING) return finishGeneration(row, task, pathChanged);
        if (strm.problem() != null) return stageFailure(ani, row, task, strm.problem());
        if (!MoviePilotStrmClient.containsCloudDirectory(CONFIG, row.savePath())) {
            return stageFailure(ani, row, null, "下载路径配置不匹配 · " + MoviePilotStrmClient.outsideCloudRoot(CONFIG, row.savePath()));
        }
        if (row.archived() && row.strmAttempts() > 0 && System.currentTimeMillis() - row.attemptStartedAt() < 5000) return false;

        OpenList.EpisodeArchive archive;
        try {
            archive = openList.checkEpisodeArchive(MoviePilotStrmClient.cloudPath(currentPath), videoMatcher(ani, row.item()));
        } catch (Exception e) {
            return stageFailure(ani, row, task, "读取 OpenList 归档目录失败 · " + failureDetail(e));
        }
        if (archive.problem() != null) return stageFailure(ani, row, task, archive.problem());
        if (archive.videos().size() > 1) {
            return fail(row, task, "本集对应多个视频文件 · " + String.join("、", archive.videos().stream()
                    .map(file -> file.getName()).toList()));
        }
        if (!archive.videos().isEmpty()) {
            var archivedTask = findTask(row, tasks);
            return generate(ani, row.archived() ? row : recordArchive(row, archivedTask), archivedTask, archive);
        }
        var candidate = running;
        if (candidate == null && task != null && !task.isCompleted() && !row.archived()) candidate = task;
        if (!TaskService.LOOP.get() && !row.manualRetry()) return false;
        if (candidate == null && (row.archived() || row.taskId() != null || row.status() == Status.DOWNLOADING)) {
            row = store.update(row.key(), Episode::needsDownload);
        }
        return download(ani, row, candidate, true);
    }

    private static boolean pathChanged(Episode row, String path) {
        if (Objects.equals(row.savePath(), path)) return false;
        try {
            return !MoviePilotStrmClient.cloudPath(row.savePath()).equals(MoviePilotStrmClient.cloudPath(path));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    private static Predicate<String> videoMatcher(Ani ani, Item item) {
        Predicate<String> match = name -> EpisodeImportProbe.archiveMatches(name, ani, item);
        File torrent = TorrentUtil.getTorrent(ani, item);
        if (torrent == null || !torrent.isFile() || !torrent.getName().endsWith(".torrent")) return match;
        try {
            var originals = Arrays.stream(TorrentMetadata.from(torrent).getFilenames())
                    .map(name -> FileUtil.getName(name.replace('\\', '/'))).toList();
            return match.or(originals::contains);
        } catch (IOException | RuntimeException e) {
            return match;
        }
    }

    private Episode recordArchive(Episode row, OpenListTaskStore.Task task) {
        return store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), old.waitingSince(),
                false, old.manualRetry(), taskId(old, task), old.strm(), null).verifiedArchive());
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
            generation.remove(row.key(), request);
        }
        updateSubscription(ani);
        return true;
    }

    private boolean finishGeneration(Episode row, OpenListTaskStore.Task task, boolean pathChanged) {
        long now = System.currentTimeMillis();
        FutureTask<Void> previous = generation.get(row.key());
        boolean expired = row.attemptStartedAt() > 0 && now - row.attemptStartedAt()
                >= MoviePilotStrmClient.timeoutMinutes(CONFIG) * 60_000L;
        String requestError = requestFailure(previous);
        if (!expired && requestError == null) return false;
        if (previous != null && generation.remove(row.key(), previous) && !previous.isDone()) previous.cancel(true);
        String reason = requestError == null ? "等待 STRM 文件超时 · " + CONFIG.getOpenListStrmRoot() + "/" + row.strm()
                : "MoviePilot 请求失败 · " + requestError;
        if (!pathChanged && row.strmAttempts() >= MAX_ATTEMPTS) return fail(row, task, reason + " · 已重试 3 次");
        if (requestError == null) logRetry(row, task, row.strmAttempts(), reason);
        store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), old.waitingSince(), false,
                old.manualRetry(), old.taskId(), old.strm(), reason + " · 等待重试"));
        return true;
    }

    private boolean generate(Ani ani, Episode row, OpenListTaskStore.Task task, OpenList.EpisodeArchive archive) {
        if (!TaskService.LOOP.get() && !row.manualRetry()) return false;
        if (row.strmAttempts() >= MAX_ATTEMPTS) return fail(row, task, "STRM 生成失败，已重试 3 次");
        MoviePilotStrmClient.Plan plan;
        try {
            plan = MoviePilotStrmClient.plan(CONFIG, archive.videos());
        } catch (Exception e) {
            return stageFailure(ani, row, task, "准备 MoviePilot 请求失败 · " + failureDetail(e));
        }

        Config snapshot = new Config().setMoviePilotHost(CONFIG.getMoviePilotHost())
                .setMoviePilotApiKey(CONFIG.getMoviePilotApiKey()).setOpenListImportTimeoutMinutes(CONFIG.getOpenListImportTimeoutMinutes());
        Episode attempt = store.update(row.key(), old -> old.generationAttempt(System.currentTimeMillis(), plan.strms().getFirst()));
        FutureTask<Void> request = new FutureTask<>(() -> {
            moviePilot.generate(snapshot, plan);
            return null;
        }) {
            @Override
            protected void done() {
                String failure = requestFailure(this);
                if (failure != null) {
                    log.warn("MoviePilot 请求失败 episode={} task={} attempt={}/{} reason={}",
                            row.item().getReName(), taskId(row, task), attempt.strmAttempts(), MAX_ATTEMPTS, failure);
                }
                Episode current = store.get(row.key());
                if (current != null && (completed(current) || current.status() == Status.FAILED)) {
                    generation.remove(row.key(), this);
                }
            }
        };
        generation.put(attempt.key(), request);
        try {
            requests.execute(request);
        } catch (RejectedExecutionException e) {
            generation.remove(attempt.key(), request);
            if (!requests.isShutdown()) throw e;
            return false;
        }
        log.info("请求 MoviePilot 生成 STRM episode={} task={} attempt={}/{} pan_path={} strm={}",
                row.item().getReName(), taskId(row, task), attempt.strmAttempts(), MAX_ATTEMPTS,
                plan.files().getFirst().get("pan_path"), CONFIG.getOpenListStrmRoot() + "/" + attempt.strm());
        return false;
    }

    private static String requestFailure(FutureTask<Void> request) {
        if (request == null || !request.isDone()) return null;
        try {
            request.get();
            return null;
        } catch (ExecutionException e) {
            return failureDetail(e.getCause());
        } catch (CancellationException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String failureDetail(Throwable error) {
        String message = safeMessage(error.getMessage());
        return message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static String safeMessage(String text) {
        return ExceptionUtils.safeServiceMessage(text, CONFIG.getMoviePilotApiKey(), CONFIG.getDownloadToolPassword());
    }

    private boolean download(Ani ani, Episode row, OpenListTaskStore.Task task, boolean allowRemoteRetry) {
        if (!TaskService.LOOP.get() && !row.manualRetry()) return false;
        if (task == null && CONFIG.getDownloadCount() > 0 && openList.activeUnmanagedTasks() >= CONFIG.getDownloadCount()) return false;
        var history = task == null ? openList.episodeTasks(row.savePath()).stream().filter(it -> !it.inFlight())
                .map(OpenListTaskStore.Task::getId).toList() : List.<String>of();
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
            if (!file.isFile() && (task == null || allowRemoteRetry && attempt.manualRetry())) {
                file = TorrentUtil.saveTorrent(ani, row.item());
            }
            if (task == null && !file.isFile()) return downloadFailure(ani, attempt, task, "种子文件获取失败");
            boolean ok = openList.downloadEpisode(ani, row.item(), row.savePath(), file.isFile() ? file : null,
                    task == null ? null : task.getId(), allowRemoteRetry && (attempt.manualRetry() || attempt.downloadAttempts() > 1), deadline);
            var current = findTask(attempt, openList.episodeTasks(row.savePath()).stream()
                    .filter(it -> !history.contains(it.getId())).toList());
            if (ok) {
                store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), System.currentTimeMillis(),
                        false, old.manualRetry(), taskId(old, current), null, "等待生成 STRM").verifiedArchive());
                return true;
            }
            return downloadFailure(ani, attempt, current, current == null ? "下载或归档失败" : reason(current, "下载或归档失败"));
        } catch (CancellationException e) {
            if (Thread.currentThread().isInterrupted()) return false;
            if (pathChanged(attempt, downloadService.getDownloadPath(ani))) {
                return downloadFailure(ani, attempt, task, "下载任务已被删除或取消");
            }
            return fail(attempt, task, "下载任务已被删除或取消，请核对文件后重试");
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) return false;
            return downloadFailure(ani, attempt, findTask(attempt, openList.episodeTasks(row.savePath()).stream()
                    .filter(it -> !history.contains(it.getId())).toList()), "下载或归档失败 · " + failureDetail(e));
        }
    }

    private boolean downloadFailure(Ani ani, Episode row, OpenListTaskStore.Task task, String reason) {
        reason = safeMessage(reason);
        boolean changed = pathChanged(row, downloadService.getDownloadPath(ani));
        if (row.downloadAttempts() >= MAX_ATTEMPTS && !changed) {
            return fail(row, task, reason + " · 已重试 3 次");
        }
        logRetry(row, task, row.downloadAttempts(), reason);
        String detail = reason + " · 等待重试";
        store.update(row.key(), old -> old.progress(Status.QUEUED, 0, old.waitingSince(), false,
                old.manualRetry(), taskId(old, task), old.strm(), detail));
        return changed;
    }

    private boolean stageFailure(Ani ani, Episode row, OpenListTaskStore.Task task, String reason) {
        reason = safeMessage(reason);
        Episode attempt = store.update(row.key(), old -> old.archived()
                ? old.generationAttempt(System.currentTimeMillis(), old.strm()) : old.downloadAttempt(System.currentTimeMillis()));
        if (!attempt.archived()) return downloadFailure(ani, attempt, task, reason);
        if (attempt.strmAttempts() >= MAX_ATTEMPTS && !pathChanged(row, downloadService.getDownloadPath(ani))) {
            return fail(attempt, task, reason + " · 已重试 3 次");
        }
        logRetry(attempt, task, attempt.strmAttempts(), reason);
        String detail = reason + " · 等待重试";
        store.update(row.key(), old -> old.progress(Status.ARCHIVED, old.startedAt(), old.waitingSince(), false,
                old.manualRetry(), taskId(old, task), old.strm(), detail));
        return false;
    }

    private boolean fail(Episode row, OpenListTaskStore.Task task, String reason) {
        String detail = safeMessage(reason);
        store.update(row.key(), old -> notify(old.progress(Status.FAILED, old.startedAt(), old.waitingSince(),
                        false, false, taskId(old, task), old.strm(), detail), "failed-" + old.turn(),
                NotificationStatusEnum.ERROR, old.item().getReName() + " 处理失败 · " + detail));
        log.error("OpenList 分集处理失败 episode={} task={} directory={} reason={}", row.item().getReName(),
                taskId(row, task), task == null ? row.savePath() : task.getSavePath(), detail);
        return true;
    }

    private static void logRetry(Episode row, OpenListTaskStore.Task task, int attempt, String reason) {
        log.warn("OpenList 分集等待重试 episode={} task={} directory={} attempt={}/{} reason={}", row.item().getReName(),
                taskId(row, task), task == null ? row.savePath() : task.getSavePath(), attempt, MAX_ATTEMPTS, reason);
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

    private void schedulePendingHistory() {
        for (Ani ani : AniUtil.ANI_LIST) {
            if (!enabled(ani) || !Boolean.TRUE.equals(ani.getEnable())) continue;
            for (Episode row : list(ani)) scheduleHistory(ani, row);
        }
    }

    private void scheduleHistory(Ani ani, Episode row) {
        if (!needsHistory(row) || historical(row) || !strmReady(row)) return;
        FutureTask<Void> strm = generation.get(row.key());
        if (strm != null && !strm.isDone()) return;
        if (historyJobs.get(row.key()) != null) return;
        if (row.historyAttempts() >= MAX_ATTEMPTS) {
            store.update(row.key(), old -> old.historyState("exhausted", exhaustedHistory(old.historyError())));
            return;
        }
        Episode attempt = store.update(row.key(), Episode::historyAttempt);
        if (attempt == null) return;
        FutureTask<Void> request = new FutureTask<>(() -> {
            registerHistory(ani, attempt);
            return null;
        });
        if (historyJobs.putIfAbsent(attempt.key(), request) != null) return;
        try {
            requests.execute(request);
        } catch (RejectedExecutionException e) {
            historyJobs.remove(attempt.key(), request);
            if (!requests.isShutdown()) throw e;
        }
    }

    private void registerHistory(Ani ani, Episode row) {
        try {
            String currentPath = downloadService.getDownloadPath(ani);
            OpenList.EpisodeArchive archive = openList.checkEpisodeArchive(
                    MoviePilotStrmClient.cloudPath(currentPath), videoMatcher(ani, row.item()));
            if (archive.problem() != null || archive.videos().size() != 1) {
                failHistory(row, archive.problem() != null ? archive.problem() : "整理记录需要唯一的网盘视频");
                return;
            }
            MoviePilotStrmClient.Plan plan = MoviePilotStrmClient.plan(CONFIG, archive.videos());
            OpenListTaskStore.Task task = findTask(row, openList.episodeTasks(row.savePath()));
            TransferHistory history = MoviePilotStrmClient.transferHistory(CONFIG, row.historySource(),
                    task == null ? null : task.getStagingPath(), plan, historyTitle(ani), historyYear(ani),
                    historyMediaId(ani), movie(ani), row.key().season(), row.key().number());
            store.update(row.key(), old -> old.rememberHistorySource(history.source()));
            Config snapshot = new Config().setMoviePilotHost(CONFIG.getMoviePilotHost())
                    .setMoviePilotApiKey(CONFIG.getMoviePilotApiKey());
            moviePilot.recordTransfer(snapshot, history);
            store.update(row.key(), old -> old.historyState("recorded", null));
            log.info("已登记 MoviePilot 整理记录 episode={} dest={}", row.item().getReName(), history.destination());
        } catch (UnsupportedHistory e) {
            store.update(row.key(), old -> old.historyState("unsupported",
                    "当前 MoviePilot 没有整理记录登记接口，联动删除无法匹配本集"));
            log.warn("MoviePilot 不支持整理记录登记，联动删除无法匹配 episode={}", row.item().getReName());
        } catch (RuntimeException e) {
            failHistory(row, failureDetail(e));
        } finally {
            historyJobs.remove(row.key());
        }
    }

    private void failHistory(Episode row, String reason) {
        String text = "联动删除未登记整理记录 · " + (reason == null || reason.isBlank() ? "MoviePilot 请求失败" : reason);
        store.update(row.key(), old -> {
            String message = old.historyAttempts() >= MAX_ATTEMPTS ? exhaustedHistory(text) : text + " · 等待重试";
            String state = old.historyAttempts() >= MAX_ATTEMPTS ? "exhausted" : null;
            return old.historyState(state, message);
        });
        log.warn("MoviePilot 整理记录未登记 episode={} attempt={}/{} reason={}",
                row.item().getReName(), row.historyAttempts(), MAX_ATTEMPTS, reason);
    }

    private static String exhaustedHistory(String reason) {
        String text = reason == null || reason.isBlank() ? "联动删除未登记整理记录" : reason.replace(" · 等待重试", "");
        return text.contains("已重试 3 次") ? text : text + " · 已重试 3 次";
    }

    private static boolean needsHistory(Episode row) {
        return row.history() == null;
    }

    private static boolean historical(Episode row) {
        return row.startedAt() == 0 && row.waitingSince() == 0 && row.strmAttempts() == 0 && !row.manualRetry();
    }

    private static boolean strmReady(Episode row) {
        try {
            return row.strm() != null && Files.isRegularFile(MoviePilotStrmClient.strmPath(CONFIG, row.strm()));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String historyTitle(Ani ani) {
        Tmdb tmdb = ani.getTmdb();
        if (tmdb != null && tmdb.getName() != null && !tmdb.getName().isBlank()) return tmdb.getName();
        return ani.getTitle();
    }

    private static String historyYear(Ani ani) {
        Tmdb tmdb = ani.getTmdb();
        if (tmdb == null || tmdb.getDate() == null) return null;
        return String.valueOf(DateUtil.year(tmdb.getDate()));
    }

    private static String historyMediaId(Ani ani) {
        Tmdb tmdb = ani.getTmdb();
        return tmdb == null ? null : tmdb.getId();
    }

    private static boolean movie(Ani ani) {
        Tmdb tmdb = ani.getTmdb();
        return tmdb != null && tmdb.getTmdbType() == TmdbTypeEnum.MOVIE;
    }
}
