package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.download.OpenList;
import ani.rss.download.OpenListTaskStore;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.Item;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.NotificationUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.ObjectUtil;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static ani.rss.service.EpisodeImportStore.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EpisodeImportServiceTest {
    private static final String SERIES = "碧蓝之海 (2018)";
    private static final String EMBY_ROOT = "/media/strm";
    private static final String CLOUD = "/animation/season3";
    private final Config config = ConfigUtil.CONFIG;
    private final OpenList openList = mock(OpenList.class);
    private final DownloadService downloads = mock(DownloadService.class);
    private final Ani ani = new Ani().setId("mikan-1").setTitle(SERIES).setSeason(3)
            .setEnable(true).setMessage(true).setOva(false).setNotDownload(List.of())
            .setCurrentEpisodeNumber(0).setTotalEpisodeNumber(8);
    private final AtomicInteger importedThrough = new AtomicInteger(4);
    private final AtomicInteger season = new AtomicInteger(3);
    private final List<String> notices = new ArrayList<>();
    private Config original;
    private boolean previousRunning;
    private HttpServer emby;
    private EpisodeImportStore store;
    private EpisodeImportService service;
    @TempDir Path temp;

    @BeforeEach
    void setUp() throws IOException {
        original = ObjectUtil.clone(config);
        previousRunning = TaskService.LOOP.getAndSet(true);
        emby = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        emby.createContext("/emby/Items", exchange -> {
            String query = URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8);
            List<?> items = List.of();
            if ("fake-token".equals(exchange.getRequestHeaders().getFirst("X-Emby-Token"))
                    && query.contains("ParentId=anime")) {
                if (query.contains("IncludeItemTypes=Series") && query.contains("Ids=series-1")) {
                    items = List.of(Map.of("Type", "Series", "Id", "series-1", "Path", EMBY_ROOT + "/" + SERIES));
                } else {
                    for (int ep = 1; ep <= importedThrough.get(); ep++) {
                        String path = EMBY_ROOT + "/" + relative(ep);
                        if (query.contains("Path=" + path)) {
                            items = List.of(Map.of("Type", "Episode", "SeriesId", "series-1", "Path", path,
                                    "ParentIndexNumber", season.get(), "IndexNumber", ep));
                            break;
                        }
                    }
                }
            }
            byte[] body = GsonStatic.toJson(Map.of("Items", items)).getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        emby.start();
        config.setDownloadToolType("OpenList").setOpenListImportEnabled(true).setAutoDisabled(false)
                .setDownloadCount(0).setDownloadRetry(1).setDelayedDownload(0).setOpenListImportTimeoutMinutes(30)
                .setOpenListDownloadTimeout(60).setEmbyImportLibraryId("anime").setEmbyImportApiKey("fake-token")
                .setProxy(false).setEmbyImportHost("http://127.0.0.1:" + emby.getAddress().getPort())
                .setOpenListStrmRoot(temp.toString()).setEmbyImportStrmRoot(EMBY_ROOT);
        when(downloads.getDownloadPath(ani)).thenReturn(CLOUD);
        when(openList.episodeTasks(CLOUD)).thenReturn(List.of());
        store = new EpisodeImportStore(temp.resolve("episodes.json").toFile());
        service = new EpisodeImportService(openList, downloads, store);
        AniUtil.ANI_LIST.add(ani);
    }

    @AfterEach
    void tearDown() {
        AniUtil.ANI_LIST.remove(ani);
        TaskService.LOOP.set(previousRunning);
        if (service != null) service.stop();
        if (emby != null) emby.stop(0);
        if (original != null) BeanUtil.copyProperties(original, config);
    }

    @Test
    void eightEpisodeQueueRequiresMatchingEmbyEntryAndSurvivesRestart() throws IOException {
        for (int ep = 1; ep <= 5; ep++) writeStrm(ep);
        seed(8);
        File file = Files.createFile(temp.resolve("six.torrent")).toFile();
        when(openList.downloadEpisode(eq(ani), any(), eq(CLOUD), eq(file), isNull(), eq(false), anyLong()))
                .thenAnswer(call -> {
                    Item item = call.getArgument(1);
                    assertEquals(6.0, item.getEpisode());
                    assertEquals(QUEUED.name(), row(7).status());
                    var job = new OpenListTaskStore.Task().setId("task-6").setName(item.getReName())
                            .setHash(item.getInfoHash()).setCompleted(true);
                    when(openList.episodeTasks(CLOUD)).thenReturn(List.of(job));
                    return true;
                });
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(eq(ani), any())).thenReturn(file);
            captureNotices(notifications);
            service.process(ani);
            for (int ep = 1; ep <= 4; ep++) assertEquals(IMPORTED.name(), row(ep).status());
            assertEquals(STRM_READY.name(), row(5).status());
            assertEquals(QUEUED.name(), row(6).status());
            assertTrue(notices.isEmpty(), "The existing four episodes are imported silently");
            verify(openList, never()).downloadEpisode(any(), any(), any(), any(), any(), anyBoolean(), anyLong());

            store.update(new EpisodeImportStore.Key(ani.getId(), 3, 5), row ->
                    row.progress(row.status(), row.startedAt(), System.currentTimeMillis() - 30 * 60_000,
                            false, false, row.taskId(), row.strm(), row.detail()));
            service.stop();
            store = new EpisodeImportStore(temp.resolve("episodes.json").toFile());
            service = new EpisodeImportService(openList, downloads, store);
            importedThrough.set(5);
            season.set(2);
            service.process(ani);
            service.process(ani);
            assertTrue(row(5).overdue());
            assertEquals(QUEUED.name(), row(6).status());
            assertEquals(1, notices.size());
            assertTrue(notices.getFirst().contains("30 分钟"));
            verify(openList, never()).downloadEpisode(any(), any(), any(), any(), any(), anyBoolean(), anyLong());

            season.set(3);
            service.process(ani);
            assertEquals(IMPORTED.name(), row(5).status());
            assertEquals(ARCHIVED.name(), row(6).status());
            assertEquals(QUEUED.name(), row(7).status());
            writeStrm(6);
            service.process(ani);
            assertEquals(STRM_READY.name(), row(6).status());
            assertEquals(QUEUED.name(), row(7).status());
            assertEquals(2, notices.size());
            verify(openList).downloadEpisode(eq(ani), any(), eq(CLOUD), eq(file), isNull(), eq(false), anyLong());
        }
    }

    @Test
    void manualRetryUsesAlreadyArchivedMediaAndDoesNotStartNextEpisode() throws IOException {
        seed(2);
        importedThrough.set(0);
        File file = Files.createFile(temp.resolve("one.torrent")).toFile();
        when(openList.downloadEpisode(any(), any(), any(), any(), any(), anyBoolean(), anyLong())).thenReturn(false);
        try (var aniUtil = mockStatic(AniUtil.class); var torrents = mockStatic(TorrentUtil.class);
             var notifications = mockStatic(NotificationUtil.class)) {
            torrents.when(() -> TorrentUtil.getTorrent(eq(ani), any())).thenReturn(file);
            captureNotices(notifications);
            service.process(ani);
            service.process(ani);
            assertEquals(FAILED.name(), row(1).status());
            assertEquals(QUEUED.name(), row(2).status());
            assertEquals(1, notices.size());
            when(openList.hasArchivedEpisode(eq(CLOUD), any(), isNull())).thenAnswer(call ->
                    call.<Predicate<String>>getArgument(1).test("碧蓝之海 (2018) - S03E01.mkv"));
            service.requestRetry(ani, 1);
            service.process(ani);
            assertEquals(ARCHIVED.name(), row(1).status());
            assertEquals(QUEUED.name(), row(2).status());
            verify(openList, times(1)).downloadEpisode(any(), any(), any(), any(), any(), anyBoolean(), anyLong());
        }
    }

    @Test
    void strmMatchingRejectsWrongShowSeasonOrEpisode() throws IOException {
        writeStrm(10);
        Path wrongSeason = temp.resolve(SERIES + "/Season 3/碧蓝之海 - S02E01.strm");
        Files.writeString(wrongSeason, "fixture");
        assertNotNull(EpisodeImportProbe.findStrm(config, ani, 1).problem());
        Files.delete(wrongSeason);
        assertNull(EpisodeImportProbe.findStrm(config, ani, 1).relativePath());
        assertFalse(EpisodeImportProbe.archiveMatches("其他番剧 - S03E01.mkv", ani, item(1)));
        assertTrue(EpisodeImportProbe.archiveMatches("[字幕组] 碧蓝之海 (2018) S03E01.mkv", ani, item(1)));
    }

    private void captureNotices(org.mockito.MockedStatic<NotificationUtil> notifications) {
        notifications.when(() -> NotificationUtil.sendTracked(eq(config), eq(ani), anyString(), anyString(),
                any(NotificationStatusEnum.class), any(BooleanSupplier.class))).thenAnswer(call -> {
            notices.add(call.getArgument(2));
            call.<BooleanSupplier>getArgument(5).getAsBoolean();
            return null;
        });
    }

    private void seed(int episodes) {
        store.discover(ani.getId(), 3, CLOUD, IntStream.rangeClosed(1, episodes)
                .mapToObj(EpisodeImportServiceTest::item).toList());
    }

    private static Item item(int episode) {
        return new Item().setEpisode((double) episode).setInfoHash("hash-" + episode)
                .setReName(SERIES + " S03E%02d".formatted(episode));
    }

    private EpisodeImportService.Row row(int episode) {
        return service.view(ani).rows().get(episode - 1);
    }

    private void writeStrm(int episode) throws IOException {
        Path path = temp.resolve(relative(episode));
        Files.createDirectories(path.getParent());
        Files.writeString(path, "fixture");
    }

    private static String relative(int episode) {
        return "%s/Season 3/碧蓝之海 - S03E%02d - 第 %d 集.strm".formatted(SERIES, episode, episode);
    }
}
