package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.config.DefaultConfigFactory;
import ani.rss.download.OpenList;
import ani.rss.download.OpenListTaskStore;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.entity.OpenListFileInfo;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.TorrentsStateEnum;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.ObjectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static ani.rss.service.EpisodeImportStore.*;
import static ani.rss.service.EpisodeImportStore.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EpisodeImportServiceTest {
    private final Config config = ConfigUtil.CONFIG;
    private final OpenList openList = mock(OpenList.class);
    private final DownloadService downloads = mock(DownloadService.class);
    private final MoviePilotStrmClient moviePilot = mock(MoviePilotStrmClient.class);
    private final Map<String, List<OpenListTaskStore.Task>> tasks = new ConcurrentHashMap<>();
    private final Map<String, List<OpenListFileInfo>> files = new ConcurrentHashMap<>();
    private final List<String> order = new CopyOnWriteArrayList<>();
    private final List<String> notices = new ArrayList<>();
    private List<Ani> previousSubscriptions;
    private Config original;
    private boolean previousRunning;
    private String previousDirectory;
    private EpisodeImportStore store;
    private EpisodeImportService service;
    private File torrent;
    @TempDir Path temp;

    @BeforeEach
    void setUp() throws Exception {
        original = ObjectUtil.clone(config);
        previousDirectory = System.getProperty("CONFIG");
        System.setProperty("CONFIG", temp.toString());
        previousRunning = TaskService.LOOP.getAndSet(true);
        previousSubscriptions = new ArrayList<>(AniUtil.ANI_LIST);
        AniUtil.ANI_LIST.clear();
        BeanUtil.copyProperties(DefaultConfigFactory.create(), config);
        config.setDownloadToolType("OpenList").setOpenListImportEnabled(true).setAutoDisabled(false)
                .setDownloadCount(0).setDelayedDownload(0).setOpenListDownloadTimeout(60)
                .setOpenListStrmRoot(Files.createDirectories(temp.resolve("strm")).toString())
                .setMoviePilotHost("http://moviepilot.test:3001").setMoviePilotApiKey("test-key")
                .setEmbyImportHost("http://must-not-contact-emby:8096");
        torrent = Files.createFile(temp.resolve("fixture.torrent")).toFile();
        when(downloads.getDownloadPath(any())).thenAnswer(call -> cloud(call.getArgument(0)));
        when(openList.episodeTasks(anyString())).thenAnswer(call -> tasks.getOrDefault(call.getArgument(0), List.of()));
        when(openList.archivedEpisodeFiles(anyString(), any(), nullable(OpenListTaskStore.Task.class))).thenAnswer(call -> {
            Predicate<String> match = call.getArgument(1);
            return files.getOrDefault(call.getArgument(0), List.of()).stream().filter(f -> match.test(f.getName())).toList();
        });
        when(openList.downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong()))
                .thenAnswer(call -> {
                    Ani ani = call.getArgument(0);
                    Item item = call.getArgument(1);
                    order.add(label(ani, item));
                    archive(ani, item);
                    return true;
                });
        doAnswer(call -> {
            MoviePilotStrmClient.Plan plan = call.getArgument(1);
            write(plan.strms().getFirst());
            return null;
        }).when(moviePilot).generate(any(), any());
        restart();
    }

    @AfterEach
    void tearDown() {
        if (service != null) service.stop();
        AniUtil.ANI_LIST.clear();
        AniUtil.ANI_LIST.addAll(previousSubscriptions);
        TaskService.LOOP.set(previousRunning);
        BeanUtil.copyProperties(original, config);
        if (previousDirectory == null) System.clearProperty("CONFIG");
        else System.setProperty("CONFIG", previousDirectory);
    }

    @Test
    void subscriptionsRotateOneEpisodeAtATimeWithoutAnyEmbyChecks() throws Exception {
        Ani a = seed("a", "番剧 A", 3);
        Ani b = seed("b", "番剧 B", 2);
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class); var http = mockStatic(HttpReq.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            captureNotices(notifications);
            drain(() -> completed(row(a, 3)) && completed(row(b, 2)));
            assertEquals(List.of("a:1", "b:1", "a:2", "b:2", "a:3"), order);
            assertEquals(3, a.getCurrentEpisodeNumber());
            assertEquals(2, b.getCurrentEpisodeNumber());
            assertEquals(5, notices.size());
            assertTrue(notices.stream().allMatch(text -> text.contains("STRM 已生成")));
            http.verifyNoInteractions();
            service.process();
            assertEquals(5, notices.size(), "Completed episodes must not notify again");
        }
    }

    @Test
    void filePresenceReleasesQueueWhileMoviePilotRequestIsStillScraping() throws Exception {
        Ani a = seed("a", "番剧 A", 2);
        seed("b", "番剧 B", 1);
        CountDownLatch created = new CountDownLatch(1);
        CountDownLatch finishScrape = new CountDownLatch(1);
        doAnswer(call -> {
            MoviePilotStrmClient.Plan plan = call.getArgument(1);
            write(plan.strms().getFirst());
            if (plan.strms().getFirst().startsWith("番剧 A/")) {
                created.countDown();
                assertTrue(finishScrape.await(5, TimeUnit.SECONDS));
            }
            return null;
        }).when(moviePilot).generate(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            captureNotices(notifications);
            service.process();
            assertTrue(created.await(2, TimeUnit.SECONDS));
            service.process();
            assertEquals(STRM_READY, row(a, 1).status());
            assertEquals(List.of("a:1", "b:1"), order);
            assertEquals(QUEUED, row(a, 2).status());
            assertEquals(1, finishScrape.getCount(), "The request must still be in flight");
        } finally { finishScrape.countDown(); }
    }

    @Test
    void waitingForMissingStrmKeepsOtherSubscriptionsQueuedEvenAfterApiSuccess() throws Exception {
        Ani a = seed("a", "番剧 A", 2);
        Ani b = seed("b", "番剧 B", 1);
        doNothing().when(moviePilot).generate(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            service.process();
            service.process();
            service.process();
            assertEquals(GENERATING, row(a, 1).status());
            assertEquals(QUEUED, row(b, 1).status());
            assertEquals(List.of("a:1"), order);
            assertFalse(service.archiveRecorded("a-1"), "Cloud archive alone is not task completion");
            var task = new TorrentsInfo().setOpenList(true).setId("a-1").setState(TorrentsStateEnum.stoppedUP).setProgress(100.0);
            service.describe(task);
            assertFalse(task.finished(), "The download API must not report overall completion before STRM exists");
            write(row(a, 1).strm());
            service.process();
            assertTrue(service.archiveRecorded("a-1"));
            service.describe(task);
            assertTrue(task.finished());
            assertEquals(List.of("a:1", "b:1"), order);
        }
    }

    @Test
    void downloadRetryBudgetSurvivesRestartAndFailureDoesNotBlockOtherEpisodes() throws Exception {
        Ani a = seed("a", "番剧 A", 2);
        Ani b = seed("b", "番剧 B", 1);
        doAnswer(call -> { order.add("a:1"); return false; }).when(openList).downloadEpisode(
                eq(a), argThat(item -> item.getEpisode() == 1), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            captureNotices(notifications);
            service.process();
            service.process();
            assertEquals(2, row(a, 1).downloadAttempts());
            restart();
            drain(() -> completed(row(a, 2)) && completed(row(b, 1)));
            assertEquals(FAILED, row(a, 1).status());
            assertEquals(4, row(a, 1).downloadAttempts());
            assertEquals(List.of("a:1", "a:1", "a:1", "a:1", "b:1", "a:2"), order);
            assertEquals(1, notices.stream().filter(text -> text.contains("处理失败")).count());
            service.process();
            assertEquals(6, order.size());
        }
    }

    @Test
    void timedOutGenerationRetriesThreeTimesThenAllowsManualRetryWithoutDownloadingAgain() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        Ani b = seed("b", "番剧 B", 1);
        doNothing().when(moviePilot).generate(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            captureNotices(notifications);
            service.process();
            for (int i = 0; i < 4; i++) { expire(a, 1); service.process(); }
            assertEquals(FAILED, row(a, 1).status());
            assertEquals(4, row(a, 1).strmAttempts());
            assertEquals(List.of("a:1", "b:1"), order);
            write(row(b, 1).strm());
            service.process();
            doAnswer(call -> { write(call.<MoviePilotStrmClient.Plan>getArgument(1).strms().getFirst()); return null; })
                    .when(moviePilot).generate(any(), any());
            service.requestRetry(a, 1);
            drain(() -> completed(row(a, 1)));
            assertEquals(List.of("a:1", "b:1"), order, "Manual STRM retry must reuse verified cloud files");
            assertEquals(1, row(a, 1).strmAttempts());
        }
    }

    @Test
    void restartWaitsForPreviouslySubmittedGenerationAndRecoversFromItsFile() throws Exception {
        Ani a = seed("a", "番剧 A", 2);
        doNothing().when(moviePilot).generate(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            service.process();
            assertEquals(GENERATING, row(a, 1).status());
            restart();
            clearInvocations(moviePilot);
            service.process();
            verifyNoInteractions(moviePilot);
            assertEquals(List.of("a:1"), order);
            write(row(a, 1).strm());
            service.process();
            assertEquals(STRM_READY, row(a, 1).status());
            assertEquals(List.of("a:1", "a:2"), order);
        }
    }

    @Test
    void existingEmptyStrmIsSufficientAndWrongSeriesOrSeasonCannotCompleteEpisode() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        Path wrong = Path.of(config.getOpenListStrmRoot()).resolve("其他番剧/Season 1/其他番剧 - S01E01.strm");
        Files.createDirectories(wrong.getParent());
        Files.writeString(wrong, "fixture");
        assertNull(EpisodeImportProbe.findStrm(config, a, 1).relativePath());
        Path target = Path.of(config.getOpenListStrmRoot()).resolve("番剧 A/Season 1/番剧 A - S01E01.strm");
        Files.createDirectories(target.getParent());
        Files.createFile(target);
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class);
             var http = mockStatic(HttpReq.class)) {
            service.process();
            assertEquals(STRM_READY, row(a, 1).status());
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), any(), anyBoolean(), anyLong());
            verifyNoInteractions(moviePilot);
            http.verifyNoInteractions();
        }
    }

    @Test
    void concurrentWakeupsCannotStartTwoSubscriptions() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        seed("b", "番剧 B", 1);
        archive(a, item(a, 1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(openList.archivedEpisodeFiles(eq(cloud(a)), any(), nullable(OpenListTaskStore.Task.class))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(2, TimeUnit.SECONDS));
            return files.get(cloud(a));
        });
        var worker = Thread.ofVirtual().start(service::process);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            service.process();
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), any(), anyBoolean(), anyLong());
            assertEquals(QUEUED, store.list("b", 1).getFirst().status());
        } finally { release.countDown(); worker.join(2000); }
    }

    @Test
    void incompleteMoviePilotConfigurationLeavesQueueIntactWithoutStartingDownloads() {
        Ani a = seed("a", "番剧 A", 1);
        config.setMoviePilotApiKey("");
        service.process();
        assertEquals(QUEUED, row(a, 1).status());
        assertEquals(0, row(a, 1).downloadAttempts());
        assertTrue(service.view(a).rows().getFirst().detail().contains("API Key"));
        verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), any(), anyBoolean(), anyLong());
        verifyNoInteractions(moviePilot);
    }

    @Test
    void legacyRowsRemainReadableAndRssRediscoveryCannotResetRetryBudget() {
        Ani a = seed("a", "番剧 A", 1);
        Key key = new Key(a.getId(), 1, 1);
        store.update(key, row -> row.downloadAttempt(1).progress(QUEUED, 0, 0, false, false, null, null, "retry"));
        store.discover(a.getId(), 1, cloud(a), List.of(item(a, 1)));
        assertEquals(1, row(a, 1).downloadAttempts());
        var json = GsonStatic.GSON.toJsonTree(row(a, 1)).getAsJsonObject();
        for (String field : List.of("downloadAttempts", "strmAttempts", "attemptStartedAt", "turn")) json.remove(field);
        Episode legacy = GsonStatic.GSON.fromJson(json, Episode.class);
        assertEquals(0, legacy.downloadAttempts());
        assertEquals(0, legacy.turn());
        assertNotNull(legacy.notices());
    }

    private void restart() {
        if (service != null) service.stop();
        store = new EpisodeImportStore(temp.resolve("episodes.json").toFile());
        service = new EpisodeImportService(openList, downloads, store, moviePilot);
    }

    private Ani seed(String id, String title, int episodes) {
        Ani ani = new Ani().setId(id).setTitle(title).setSeason(1).setEnable(true).setMessage(true)
                .setOva(false).setNotDownload(List.of()).setCurrentEpisodeNumber(0).setTotalEpisodeNumber(episodes);
        AniUtil.ANI_LIST.add(ani);
        store.discover(id, 1, cloud(ani), IntStream.rangeClosed(1, episodes).mapToObj(ep -> item(ani, ep)).toList());
        return ani;
    }

    private void archive(Ani ani, Item item) {
        var task = new OpenListTaskStore.Task().setId(ani.getId() + "-" + (int) item.getEpisode().doubleValue())
                .setName(item.getReName()).setHash(item.getInfoHash()).setCompleted(true)
                .setSavePath(cloud(ani)).setFiles(List.of(item.getReName() + ".mkv"));
        tasks.computeIfAbsent(cloud(ani), ignored -> new CopyOnWriteArrayList<>()).add(task);
        files.computeIfAbsent(cloud(ani), ignored -> new CopyOnWriteArrayList<>()).add(new OpenListFileInfo()
                .setPath(cloud(ani)).setName(item.getReName() + ".mkv").setSize(1024L).setIsDir(false));
    }

    private static Item item(Ani ani, int episode) {
        return new Item().setEpisode((double) episode).setInfoHash(ani.getId() + "-hash-" + episode)
                .setReName(ani.getTitle() + " - S01E%02d".formatted(episode));
    }

    private static String cloud(Ani ani) { return "/115/Media/Animation/Link/" + ani.getTitle() + "/Season 1"; }
    private static String label(Ani ani, Item item) { return ani.getId() + ":" + (int) item.getEpisode().doubleValue(); }
    private Episode row(Ani ani, int episode) { return store.get(new Key(ani.getId(), 1, episode)); }

    private void write(String relative) throws IOException {
        Path path = Path.of(config.getOpenListStrmRoot()).resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, "fixture");
    }

    private void expire(Ani ani, int episode) {
        store.update(row(ani, episode).key(), row -> {
            var json = GsonStatic.GSON.toJsonTree(row).getAsJsonObject();
            json.addProperty("attemptStartedAt", System.currentTimeMillis() - 31 * 60_000L);
            return GsonStatic.GSON.fromJson(json, Episode.class);
        });
    }

    private void drain(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) { service.process(); Thread.sleep(5); }
        assertTrue(done.getAsBoolean(), "Queue did not reach expected state");
    }

    private void captureNotices(org.mockito.MockedStatic<NotificationUtil> notifications) {
        notifications.when(() -> NotificationUtil.sendTracked(eq(config), any(), anyString(), anyString(),
                any(NotificationStatusEnum.class), any(BooleanSupplier.class))).thenAnswer(call -> {
            notices.add(call.getArgument(2));
            call.<BooleanSupplier>getArgument(5).getAsBoolean();
            return null;
        });
    }
}
