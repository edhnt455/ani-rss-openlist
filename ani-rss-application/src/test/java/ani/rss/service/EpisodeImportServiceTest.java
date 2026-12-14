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
import wushuo.tmdb.api.entity.Tmdb;
import wushuo.tmdb.api.enums.TmdbTypeEnum;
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
        when(openList.checkEpisodeArchive(anyString(), any())).thenAnswer(call -> {
            Predicate<String> match = call.getArgument(1);
            String path = call.getArgument(0);
            var videos = files.getOrDefault(path, List.of()).stream().filter(f -> match.test(f.getName())).toList();
            return new OpenList.EpisodeArchive(path, videos, null);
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
    void completedTaskInSameFolderDoesNotBlockRedownloadWhenVideoIsMissing() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        archive(a, item(a, 1));
        files.remove(cloud(a));
        store.update(row(a, 1).key(), row -> row.progress(ARCHIVED, 0, 0, false, false, "a-1", null, null).verifiedArchive());
        doAnswer(call -> {
            tasks.put(cloud(a), List.of(tasks.get(cloud(a)).getFirst(), new OpenListTaskStore.Task().setId("replacement")
                    .setName(item(a, 1).getReName()).setSavePath(cloud(a)).setCompleted(true).setSubmittedAt(1)));
            files.put(cloud(a), List.of(video(cloud(a), item(a, 1).getReName() + ".mkv")));
            return true;
        }).when(openList).downloadEpisode(eq(a), any(), eq(cloud(a)), eq(torrent), isNull(), anyBoolean(), anyLong());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> completed(row(a, 1)));
            assertEquals("replacement", row(a, 1).taskId());
            verify(openList).downloadEpisode(eq(a), any(), eq(cloud(a)), eq(torrent), isNull(), anyBoolean(), anyLong());
        }
    }

    @Test
    void archiveOutsideConfiguredRootExplainsBothPathsWithoutSendingMoviePilotRequest() {
        Ani a = seed("a", "番剧 A", 1);
        archive(a, item(a, 1));
        config.setOpenListStrmCloudRoot("/115/Other");
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            service.process();
            assertTrue(row(a, 1).detail().contains(cloud(a)));
            assertTrue(row(a, 1).detail().contains("/115/Other"));
            assertTrue(row(a, 1).detail().startsWith("下载路径配置不匹配"));
            verify(openList, never()).checkEpisodeArchive(anyString(), any());
            verifyNoInteractions(moviePilot);
        }
    }

    @Test
    void retryReusesMovedVideoUnderCorrectedDownloadPathEvenAfterRename() throws Exception {
        Ani a = seed("a", "药屋少女的呢喃 (2023)", 1).setSeason(3);
        String oldDirectory = "/115/Media/Animation/Normal/药屋少女的呢喃 (2023)/Season 3";
        String currentDirectory = "/115/Media/Animation/Link/药屋少女的呢喃 (2023)/Season 3";
        Item episode = new Item().setEpisode(5.0).setReName("药屋少女的呢喃 (2023) S03E05");
        store.discover(a.getId(), 3, oldDirectory, List.of(episode));
        var key = new Key(a.getId(), 3, 5);
        store.update(key, row -> row.progress(FAILED, 0, 0, false, false, "a-5", null, "old failure"));
        var task = new OpenListTaskStore.Task().setId("a-5").setSavePath(oldDirectory).setCompleted(true);
        tasks.put(oldDirectory, List.of(task));
        when(downloads.getDownloadPath(a)).thenReturn(currentDirectory);
        var relocated = new OpenListFileInfo().setPath(currentDirectory).setName("药屋少女的呢喃 - S03E05 - 第 5 集.mp4")
                .setSize(353871055L).setIsDir(false);
        files.put(currentDirectory, List.of(relocated, video(currentDirectory, "药屋少女的呢喃 - S03E06.mp4")));
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            service.process();
            assertEquals(FAILED, store.get(key).status());
            service.requestRetry(a, 5);
            drain(() -> store.get(key).status() == STRM_READY);
            assertTrue(store.get(key).strm().endsWith("S03E05 - 第 5 集.strm"));
            verify(moviePilot).generate(any(), argThat(plan -> plan.files().getFirst().get("pan_path").equals(
                    "/Media/Animation/Link/药屋少女的呢喃 (2023)/Season 3/药屋少女的呢喃 - S03E05 - 第 5 集.mp4")));
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
            verify(openList, never()).checkEpisodeArchive(eq(oldDirectory), any());
        }
    }

    @Test
    void cachedTorrentIdentifiesAnUnrenamedVideoWithoutDownloadingAgain() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        Files.writeString(torrent.toPath(), "d4:infod6:lengthi100e4:name6:01.mkv6:pieces20:00000000000000000000ee");
        files.put(cloud(a), List.of(video(cloud(a), "01.mkv")));
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> completed(row(a, 1)));
            verify(moviePilot).generate(any(), argThat(plan -> (cloud(a).substring("/115".length()) + "/01.mkv")
                    .equals(plan.files().getFirst().get("pan_path"))));
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
        }
    }

    @Test
    void wrongDownloadPathStopsBeforeSubmittingAndRetryUsesTheCorrectedPath() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        String oldDirectory = cloud(a).replace("/Link/", "/Normal/");
        store.discover(a.getId(), 1, oldDirectory, List.of(item(a, 1)));
        when(downloads.getDownloadPath(a)).thenReturn(oldDirectory);
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            for (int attempt = 0; attempt < EpisodeImportService.MAX_ATTEMPTS; attempt++) service.process();
            assertEquals(FAILED, row(a, 1).status());
            assertTrue(row(a, 1).detail().contains("下载路径配置不匹配"));
            assertTrue(order.isEmpty());
            when(downloads.getDownloadPath(a)).thenReturn(cloud(a));
            service.requestRetry(a, 1);
            drain(() -> completed(row(a, 1)));
            assertEquals(cloud(a), row(a, 1).savePath());
            assertEquals(List.of("a:1"), order);
        }
    }

    @Test
    void changedPathIgnoresOldArchiveAndRestartsBothRetryBudgets() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        archive(a, item(a, 1));
        String target = cloud(a).replace("/Season 1", "/新目录/Season 1");
        store.update(row(a, 1).key(), row -> row.downloadAttempt(1).downloadAttempt(2).generationAttempt(3, null)
                .progress(ARCHIVED, 0, 0, false, false, "a-1", null, null));
        when(downloads.getDownloadPath(a)).thenReturn(target);
        doAnswer(call -> {
            files.put(target, List.of(video(target, item(a, 1).getReName() + ".mkv")));
            return true;
        }).when(openList).downloadEpisode(eq(a), any(), eq(target), eq(torrent), isNull(), eq(false), anyLong());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> completed(row(a, 1)));
            assertEquals(target, row(a, 1).savePath());
            assertEquals(1, row(a, 1).downloadAttempts());
            assertEquals(1, row(a, 1).strmAttempts());
            verify(openList, never()).checkEpisodeArchive(eq(cloud(a)), any());
            verify(openList).downloadEpisode(eq(a), any(), eq(target), eq(torrent), isNull(), eq(false), anyLong());
            verify(moviePilot).generate(any(), argThat(plan -> plan.files().getFirst().get("pan_path").toString().contains("/新目录/")));
        }
    }

    @Test
    void resumedOldDownloadFinishesBeforeLookingOnlyInNewDirectory() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        String oldPath = cloud(a);
        String target = oldPath.replace("/Season 1", "/新目录/Season 1");
        var running = new OpenListTaskStore.Task().setId("old-running").setSavePath(oldPath)
                .setName(item(a, 1).getReName()).setState("Running");
        tasks.put(oldPath, List.of(running));
        store.update(row(a, 1).key(), row -> row.downloadAttempt(1).downloadAttempt(2).downloadAttempt(3)
                .downloadAttempt(System.currentTimeMillis())
                .progress(DOWNLOADING, System.currentTimeMillis(), 0, false, false, running.getId(), null, null));
        when(downloads.getDownloadPath(a)).thenReturn(target);
        files.put(target, List.of(video(target, item(a, 1).getReName() + ".mkv")));
        doAnswer(call -> {
            verify(openList, never()).checkEpisodeArchive(anyString(), any());
            verifyNoInteractions(moviePilot);
            running.setCompleted(true);
            return true;
        }).when(openList).downloadEpisode(eq(a), any(), eq(oldPath), eq(torrent), eq(running.getId()), eq(false), anyLong());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> completed(row(a, 1)));
            verify(openList, times(1)).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
            verify(openList, never()).checkEpisodeArchive(eq(oldPath), any());
            assertEquals(0, row(a, 1).downloadAttempts());
            assertEquals(target, row(a, 1).savePath());
        }
    }

    @Test
    void equivalentPathDoesNotResetAttempts() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        store.update(row(a, 1).key(), row -> row.downloadAttempt(1).downloadAttempt(2)
                .progress(QUEUED, 0, 0, false, false, null, null, null));
        when(downloads.getDownloadPath(a)).thenReturn(cloud(a).replace("/Season 1", "//Season 1/"));
        files.put(cloud(a), List.of(video(cloud(a), item(a, 1).getReName() + ".mkv")));
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            drain(() -> completed(row(a, 1)));
            assertEquals(2, row(a, 1).downloadAttempts());
            assertEquals(cloud(a), row(a, 1).savePath());
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
        }
    }

    @Test
    void changedPathKeepsWaitingForSubmittedGenerationAndAcceptsItsOutput() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        a.setTmdb(new Tmdb().setId("1396").setName("番剧 A").setTmdbType(TmdbTypeEnum.TV));
        archive(a, item(a, 1));
        var requested = new CountDownLatch(1);
        doAnswer(call -> { requested.countDown(); return null; }).when(moviePilot).generate(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            service.process();
            assertTrue(requested.await(2, TimeUnit.SECONDS));
            String expected = row(a, 1).strm();
            String target = cloud(a).replace("/Season 1", "/新目录/Season 1");
            files.put(target, List.of(video(target, item(a, 1).getReName() + ".mkv")));
            when(downloads.getDownloadPath(a)).thenReturn(target);
            service.process();
            assertEquals(GENERATING, row(a, 1).status());
            verify(openList, never()).checkEpisodeArchive(eq(target), any());
            write(expected);
            service.process();
            assertEquals(STRM_READY, row(a, 1).status());
            assertEquals(expected, row(a, 1).strm());
            drain(() -> "recorded".equals(row(a, 1).history()));
            verify(moviePilot, times(1)).generate(any(), any());
            verify(openList, times(1)).checkEpisodeArchive(eq(target), any());
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
        }
    }

    @Test
    void timeoutOnFourthAttemptStillUsesNewPathAndFreshBudget() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        String target = cloud(a).replace("/Season 1", "/新目录/Season 1");
        store.update(row(a, 1).key(), row -> row.generationAttempt(1, null).generationAttempt(2, null)
                .generationAttempt(3, null).generationAttempt(4, "番剧 A/Season 1/番剧 A - S01E01.strm"));
        when(downloads.getDownloadPath(a)).thenReturn(target);
        files.put(target, List.of(video(target, item(a, 1).getReName() + ".mkv")));
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            drain(() -> completed(row(a, 1)));
            assertEquals(1, row(a, 1).strmAttempts());
            assertEquals(target, row(a, 1).savePath());
            verify(openList, never()).checkEpisodeArchive(eq(cloud(a)), any());
        }
    }

    @Test
    void directoryReadFailureAndAmbiguousMatchesNeverSubmitDownloads() {
        Ani a = seed("a", "番剧 A", 1);
        String fullHd = item(a, 1).getReName() + " - 1080p.mkv";
        String ultraHd = item(a, 1).getReName() + " - 4K.mkv";
        when(openList.checkEpisodeArchive(eq(cloud(a)), any()))
                .thenThrow(new IllegalStateException("permission denied"))
                .thenReturn(new OpenList.EpisodeArchive(cloud(a), List.of(video(cloud(a), fullHd), video(cloud(a), ultraHd)), null));
        try (var aniUtil = mockStatic(AniUtil.class); var notifications = mockStatic(NotificationUtil.class)) {
            service.process();
            assertTrue(row(a, 1).detail().contains("permission denied"));
            service.process();
            assertEquals(FAILED, row(a, 1).status());
            assertTrue(row(a, 1).detail().contains(fullHd));
            assertTrue(row(a, 1).detail().contains(ultraHd));
            verify(openList, never()).downloadEpisode(any(), any(), anyString(), any(), nullable(String.class), anyBoolean(), anyLong());
            verifyNoInteractions(moviePilot);
        }
    }

    @Test
    void concurrentWakeupsCannotStartTwoSubscriptions() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        seed("b", "番剧 B", 1);
        archive(a, item(a, 1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(2, TimeUnit.SECONDS));
            return new OpenList.EpisodeArchive(cloud(a), files.get(cloud(a)), null);
        }).when(openList).checkEpisodeArchive(eq(cloud(a)), any());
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
    void strmFileStillCompletesWhenTransferHistoryIsRegisteredForLinkedDelete() throws Exception {
        Ani a = seed("a", "番剧 A", 2);
        a.setTmdb(new Tmdb().setId("1396").setName("番剧 A").setTmdbType(TmdbTypeEnum.TV));
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> "recorded".equals(row(a, 1).history()) && completed(row(a, 2)));
            assertEquals(STRM_READY, row(a, 1).status());
            var history = org.mockito.ArgumentCaptor.forClass(MoviePilotStrmClient.TransferHistory.class);
            verify(moviePilot, atLeastOnce()).recordTransfer(any(), history.capture());
            var recorded = history.getAllValues().stream().filter(item -> "E01".equals(item.episodes())).findFirst().orElseThrow();
            assertEquals("115网盘Plus", recorded.storage());
            assertEquals("/Media/Animation/Link/番剧 A/Season 1/番剧 A - S01E01.mkv", recorded.destination());
            assertEquals("/Media/Animation/Link/番剧 A/Season 1/.ani-rss-openlist-source/番剧 A - S01E01.mkv", recorded.source());
            assertEquals("番剧 A", recorded.title());
            assertEquals("1396", recorded.mediaId());
            assertEquals("电视剧", recorded.type());
            assertEquals("S01", recorded.seasons());
            assertEquals("E01", recorded.episodes());
            assertEquals(STRM_READY, row(a, 2).status(), "History registration must not hold the next episode");
        }
    }

    @Test
    void historyFailureStaysVisibleWithoutRevokingStrmAndCanBeRetried() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        a.setTmdb(new Tmdb().setId("1396").setName("番剧 A"));
        doThrow(new IllegalStateException("MoviePilot API 返回 HTTP 422 · 目标文件不存在"))
                .when(moviePilot).recordTransfer(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> "exhausted".equals(row(a, 1).history()));
            assertEquals(STRM_READY, row(a, 1).status());
            assertTrue(service.view(a).rows().getFirst().detail().contains("目标文件不存在"));
            assertTrue(service.view(a).rows().getFirst().detail().contains("已重试 3 次"));
            verify(moviePilot, times(4)).recordTransfer(any(), any());
            doNothing().when(moviePilot).recordTransfer(any(), any());
            service.requestRetry(a, 1);
            drain(() -> "recorded".equals(row(a, 1).history()));
            assertEquals(STRM_READY, row(a, 1).status());
            assertNull(service.view(a).rows().getFirst().detail());
        }
    }

    @Test
    void moviePilotWithoutHistoryApiKeepsStrmSuccess() throws Exception {
        Ani a = seed("a", "番剧 A", 1);
        a.setTmdb(new Tmdb().setId("1396").setName("番剧 A"));
        doThrow(new MoviePilotStrmClient.UnsupportedHistory()).when(moviePilot).recordTransfer(any(), any());
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(any(), any())).thenReturn(torrent);
            drain(() -> "unsupported".equals(row(a, 1).history()) && row(a, 1).status() == STRM_READY);
            assertEquals(STRM_READY, row(a, 1).status());
            verify(moviePilot, times(1)).recordTransfer(any(), any());
            service.process();
            verify(moviePilot, times(1)).recordTransfer(any(), any());
            assertTrue(service.view(a).rows().getFirst().detail().contains("没有整理记录登记接口"));
        }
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
        assertEquals(0, legacy.historyAttempts());
        assertNull(legacy.history());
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

    private static OpenListFileInfo video(String path, String name) {
        return new OpenListFileInfo().setPath(path).setName(name).setSize(1024L).setIsDir(false);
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
