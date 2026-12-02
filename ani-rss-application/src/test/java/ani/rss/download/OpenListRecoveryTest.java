package ani.rss.download;

import ani.rss.entity.*;
import ani.rss.entity.torrent.TorrentsInfo;
import ani.rss.enums.TorrentsStateEnum;
import ani.rss.util.other.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OpenListRecoveryTest {
    @TempDir Path directory;
    private final OpenListUtil api = mock(OpenListUtil.class);

    private OpenListTaskStore.CollectionFile entry(String source, String target, long size) {
        return new OpenListTaskStore.CollectionFile().setSource(source).setTarget(target).setLength(size);
    }
    private OpenListFileInfo file(String path, String name, long size) {
        return new OpenListFileInfo().setPath(path).setName(name).setSize(size).setIsDir(false);
    }
    private OpenListTaskStore store(List<OpenListTaskStore.CollectionFile> entries) {
        var store = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        store.submitted(new OpenListTaskStore.Task().setId("task").setHash("hash").setName("E01")
                .setSavePath("/anime").setStagingPath("/anime/.stage").setOrdinaryFiles(entries)
                .setSubmittedAt(System.currentTimeMillis()));
        store.failed("task", "code: 10008, 任务已存在");
        when(api.taskInfo("task")).thenReturn(Optional.of(new OpenListTaskInfo().setId("task")
                .setState(OpenListTaskInfo.State.Failed).setError("code: 10008")));
        return store;
    }
    private OpenList downloader(OpenListTaskStore store) {
        var downloader = mock(OpenList.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(downloader, "openListUtil", api);
        ReflectionTestUtils.setField(downloader, "taskStore", store);
        ReflectionTestUtils.setField(downloader, "deletingTasks", ConcurrentHashMap.newKeySet());
        doReturn(List.of()).when(downloader).newTags(any(), any());
        return downloader;
    }
    private void stageComplete() {
        when(api.findFiles("/anime/.stage")).thenReturn(List.of(file("/anime/.stage", "01.mkv", 100)));
        when(api.fsListChecked("/anime", true)).thenReturn(List.of(), List.of(file("/anime", "E01.mkv", 100)));
        when(api.fsBatchRename(anyList(), anyString())).thenReturn(true);
    }
    @Test
    void archiveLookupOnlyScansCurrentPathAndDoesNotRequireAnExactRecordedSizeOrSubtitles() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100), entry("01.ass", "E01.ass", 10)));
        when(api.fsListChecked("/new-root", true)).thenReturn(List.of(file("/new-root", "E01.mkv", 99),
                file("/new-root", "E02.mkv", 100)));
        var archive = downloader(store).checkEpisodeArchive("/new-root", name -> name.startsWith("E01"));
        assertNull(archive.problem());
        assertEquals(List.of(file("/new-root", "E01.mkv", 99)), archive.videos());
        verify(api, never()).fsListChecked("/anime", true);
    }

    @Test
    void archiveLookupDistinguishesMissingDirectoryFromInvalidVideoAndReadFailure() {
        var downloader = downloader(store(List.of()));
        when(api.fsListChecked("/link", true)).thenThrow(new IllegalStateException("OpenList fs/list: object not found"))
                .thenReturn(List.of(file("/link", "E01.mkv", 0)))
                .thenThrow(new IllegalStateException("OpenList fs/list: permission denied"));
        var missing = downloader.checkEpisodeArchive("/link", name -> true);
        assertTrue(missing.videos().isEmpty());
        assertNull(missing.problem());
        var invalid = downloader.checkEpisodeArchive("/link", name -> true);
        assertTrue(invalid.videos().isEmpty());
        assertTrue(invalid.problem().contains("E01.mkv"));
        assertThrows(IllegalStateException.class, () -> downloader.checkEpisodeArchive("/link", name -> true));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "object not found",
            "failed get objs: failed get dir: object not found",
            "failed get objs: failed get dir: failed to get obj: object not found"
    })
    void firstDownloadCreatesSeasonAndStagingDirectoriesAfterMissingArchive(String message) throws Exception {
        String path = "/115/Media/Animation/Link/新番 (2026)/Season 1";
        var store = new OpenListTaskStore(directory.resolve("fresh.json").toFile());
        var downloader = downloader(store);
        var created = new HashSet<String>();
        var moved = new AtomicBoolean();
        when(api.fsListChecked(path, true)).thenAnswer(call -> {
            if (!created.contains(path)) throw new IllegalStateException("OpenList fs/list: " + message);
            var files = new ArrayList<OpenListFileInfo>();
            if (moved.get()) files.add(file(path, store.get("new-task").getFiles().getFirst(), 100));
            created.stream().filter(target -> !target.equals(path)).forEach(target ->
                    files.add(new OpenListFileInfo()
                            .setName(target.substring(target.lastIndexOf('/') + 1)).setIsDir(true)));
            return files;
        });
        when(api.mkdir(anyString())).thenAnswer(call -> {
            String target = call.getArgument(0);
            if (!target.equals(path)) assertTrue(created.contains(path), "Create the season directory before staging");
            created.add(target);
            return true;
        });
        when(api.fsAddOfflineDownload(anyString(), anyString(), anyString())).thenAnswer(call -> {
            assertTrue(created.contains(call.<String>getArgument(1)), "Create staging before submitting the download");
            return "new-task";
        });
        when(api.findFiles(anyString())).thenAnswer(call -> moved.get()
                ? List.of() : List.of(file(call.getArgument(0), "01.mkv", 100)));
        when(api.fsRemove(eq(path), anyList())).thenAnswer(call -> {
            for (String name : call.<List<String>>getArgument(1)) created.remove(path + "/" + name);
            return true;
        });
        when(api.fsBatchRename(anyList(), anyString())).thenReturn(true);
        doAnswer(call -> { moved.set(true); return null; })
                .when(api).fsMoveAndWait(anyString(), eq(path), anyList(), anyLong());
        Path seed = directory.resolve("new.torrent");
        Files.writeString(seed, "d4:infod6:lengthi100e4:name6:01.mkv6:pieces20:00000000000000000000ee", StandardCharsets.US_ASCII);

        assertTrue(downloader.checkEpisodeArchive(path, name -> true).videos().isEmpty());
        assertTrue(downloader.downloadEpisode(new Ani(), new Item().setReName("E01"), path,
                seed.toFile(), null, false, System.currentTimeMillis() + 60_000));
        assertTrue(store.get("new-task").isCompleted());
        assertFalse(created.contains(store.get("new-task").getStagingPath()), "Clean empty staging before returning success");
        assertEquals(1, downloader.checkEpisodeArchive(path, name -> true).videos().size());
        var calls = inOrder(api);
        calls.verify(api).mkdir(path);
        calls.verify(api).mkdir(store.get("new-task").getStagingPath());
        calls.verify(api).fsAddOfflineDownload(anyString(), eq(store.get("new-task").getStagingPath()), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "permission denied",
            "failed get objs: failed get dir: permission denied",
            "failed get objs: failed get dir: storage not found",
            "failed get objs: failed get dir: connection refused",
            "failed get objs: failed get dir: object not found in cache: permission denied"
    })
    void archiveLookupPreservesStorageAndReadErrors(String message) {
        when(api.fsListChecked("/link", true)).thenThrow(new IllegalStateException("OpenList fs/list: " + message));
        var downloader = downloader(new OpenListTaskStore(directory.resolve("fresh.json").toFile()));
        var error = assertThrows(IllegalStateException.class, () -> downloader.checkEpisodeArchive("/link", name -> true));
        assertEquals("OpenList fs/list: " + message, error.getMessage());
        verify(api, never()).mkdir(anyString());
        verify(api, never()).fsAddOfflineDownload(anyString(), anyString(), anyString());
    }

    @Test
    void completedSameDirectoryTaskCannotBlockNewOfflineSubmission() throws Exception {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        store.completed("task", List.of("E01.mkv"), 100);
        Path seed = directory.resolve("hash.torrent");
        Files.writeString(seed, "d4:infod6:lengthi100e4:name6:01.mkv6:pieces20:00000000000000000000ee");
        when(api.mkdir(anyString())).thenReturn(true);
        when(api.fsAddOfflineDownload(anyString(), startsWith("/anime/"), any())).thenReturn("new-task");
        when(api.taskInfo("new-task")).thenReturn(Optional.of(new OpenListTaskInfo().setState(OpenListTaskInfo.State.Failed)));

        assertFalse(downloader(store).downloadEpisode(new Ani(), new Item().setReName("E01"), "/anime",
                seed.toFile(), null, false, System.currentTimeMillis() + 60_000));
        assertTrue(store.get("task").isCompleted());
        assertEquals("/anime", store.get("new-task").getSavePath());
        verify(api).fsAddOfflineDownload(anyString(), startsWith("/anime/"), any());
        verify(api, never()).taskInfo("task");
    }

    @Test
    void duplicateProviderFailureWithCompleteFilesArchivesBeforeQueryOrRetry() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        stageComplete();
        var list = downloader(store).getTorrentsInfos();
        assertEquals(TorrentsStateEnum.stoppedUP, list.getFirst().getState());
        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        assertTrue(restored.get("task").isCompleted());
        assertNull(restored.get("task").getError());
        assertEquals(100L, restored.get("task").getFileSizes().get("E01.mkv"));
        verify(api, never()).taskInfo(anyString());
        verify(api, never()).taskRetry(anyString());
        verify(api, never()).fsAddOfflineDownload(anyString(), anyString(), anyString());
    }

    @Test
    void managedRetryRestartsFailedProviderWithoutResubmittingMagnet() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles("/anime/.stage")).thenReturn(List.of());
        when(api.fsListChecked("/anime", true)).thenReturn(List.of());
        when(api.taskRetry("task")).thenReturn(true);
        var downloader = downloader(store);
        assertFalse(downloader.downloadEpisode(new Ani(), new Item().setReName("E01"), "/anime",
                null, "task", true, System.currentTimeMillis() + 60_000));
        verify(api).taskRetry("task");
        verify(api, never()).fsAddOfflineDownload(anyString(), anyString(), anyString());
        assertTrue(store.get("task").isManagedEpisode());
    }

    @Test
    void manualEpisodeRetryArchivesCompleteStagingFilesBeforeRetryingTheProvider() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        stageComplete();
        var downloader = downloader(store);
        assertTrue(downloader.downloadEpisode(new Ani(), new Item().setReName("E01"), "/anime",
                null, "task", true, System.currentTimeMillis() + 60_000));
        assertTrue(store.get("task").isManagedEpisode());
        assertTrue(store.get("task").isCompleted());
        verify(api, never()).taskInfo(anyString());
        verify(api, never()).taskRetry(anyString());
        verify(api, never()).fsAddOfflineDownload(anyString(), anyString(), anyString());
    }
    @Test
    void incompleteFileIsNotCompletedOrMutated() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "01.mkv", 99)));
        assertEquals(TorrentsStateEnum.error, downloader(store).getTorrentsInfos().getFirst().getState());
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
        verify(api, never()).fsMoveAndWait(anyString(), anyString(), anyList(), anyLong());
    }
    @Test
    void oneVideoDoesNotProveMissingSubtitleComplete() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100), entry("01.chs.ass", "E01.chs.ass", 10)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "01.mkv", 100)));
        downloader(store).getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
    }
    @Test
    void providerSuccessCannotOverrideIncompleteSourceFiles() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "01.mkv", 99)));
        when(api.taskInfo("task")).thenReturn(Optional.of(new OpenListTaskInfo().setId("task")
                .setState(OpenListTaskInfo.State.Succeeded)));
        downloader(store).getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
        verify(api, never()).fsMoveAndWait(anyString(), anyString(), anyList(), anyLong());
    }

    @Test
    void missingDestinationAfterMoveRetainsPlanAndDoesNotMarkComplete() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "01.mkv", 100)));
        when(api.fsListChecked("/anime", true)).thenReturn(List.of());
        when(api.fsBatchRename(anyList(), anyString())).thenReturn(true);
        downloader(store).getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        assertTrue(store.get("task").isCollectionPlanned());
        assertEquals("/anime/.stage/01.mkv", store.get("task").getOrdinaryFiles().getFirst().getResolvedPath());
    }

    @Test
    void ambiguousSourcePathsCannotBeAdopted() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage/A", "01.mkv", 100),
                file("/anime/.stage/B", "01.mkv", 100)));
        downloader(store).getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
    }
    @Test
    void preexistingTargetWithoutArchivePlanIsNotMarkedComplete() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "01.mkv", 100)));
        when(api.fsListChecked("/anime", true)).thenReturn(List.of(file("/anime", "E01.mkv", 100)));
        downloader(store).getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
        verify(api, never()).fsMoveAndWait(anyString(), anyString(), anyList(), anyLong());
    }
    @Test
    void networkFailureDuringFileCheckDoesNotEraseTaskOrMarkComplete() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.findFiles(anyString())).thenThrow(new IllegalStateException("network unavailable"));
        downloader(store).getTorrentsInfos();
        assertNotNull(store.get("task"));
        assertFalse(store.get("task").isCompleted());
        verify(api, never()).taskRetry(anyString());
    }
    @Test
    void restartResumesRenamedSubtitleAfterVideoAlreadyMoved() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100), entry("01.chs.ass", "E01.chs.ass", 10)));
        var entries = store.get("task").getOrdinaryFiles();
        entries.get(0).setResolvedPath("/anime/.stage/01.mkv");
        entries.get(1).setResolvedPath("/anime/.stage/01.chs.ass");
        store.planOrdinary("task", entries);
        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        when(api.findFiles(anyString())).thenReturn(List.of(file("/anime/.stage", "E01.chs.ass", 10)));
        when(api.fsListChecked("/anime", true)).thenReturn(List.of(file("/anime", "E01.mkv", 100)),
                List.of(file("/anime", "E01.mkv", 100)), List.of(file("/anime", "E01.mkv", 100)),
                List.of(file("/anime", "E01.mkv", 100), file("/anime", "E01.chs.ass", 10)));
        downloader(restored).getTorrentsInfos();
        assertTrue(restored.get("task").isCompleted());
        verify(api, never()).fsBatchRename(anyList(), anyString());
        verify(api).fsMoveAndWait(eq("/anime/.stage"), eq("/anime"), eq(List.of("E01.chs.ass")), anyLong());
    }
    @Test
    void existingFailedTaskDoesNotReturnSuccessOrSubmitAgain() throws Exception {
        var store = store(List.of());
        store.submitted(new OpenListTaskStore.Task().setId("task").setHash("hash").setName("E01")
                .setSavePath("/anime").setStagingPath("/anime/.stage").setRetries(100));
        when(api.findFiles(anyString())).thenReturn(List.of());
        try (var torrents = mockStatic(TorrentUtil.class)) {
            var file = directory.resolve("hash.torrent").toFile();
            torrents.when(() -> TorrentUtil.getMagnet(file)).thenReturn("magnet:?xt=urn:btih:hash");
            assertFalse(downloader(store).download(new Ani(), new Item().setReName("E01"), "/anime", file));
        }
        verify(api, never()).fsAddOfflineDownload(anyString(), anyString(), anyString());
        verify(api, never()).taskRetry(anyString());
    }
    @Test
    void newSubmissionPersistsExpectedFilesBeforeProviderFailure() throws Exception {
        Path seed = directory.resolve("new.torrent");
        Files.writeString(seed, "d4:infod6:lengthi100e4:name6:01.mkv6:pieces20:00000000000000000000ee", StandardCharsets.US_ASCII);
        var store = new OpenListTaskStore(directory.resolve("fresh.json").toFile());
        when(api.mkdir(anyString())).thenReturn(true);
        when(api.fsAddOfflineDownload(anyString(), anyString(), anyString())).thenReturn("new-task");
        when(api.findFiles(anyString())).thenReturn(List.of());
        when(api.taskInfo("new-task")).thenAnswer(call -> {
            var saved = new OpenListTaskStore(directory.resolve("fresh.json").toFile()).get("new-task");
            assertEquals("01.mkv", saved.getOrdinaryFiles().getFirst().getSource());
            assertEquals(100, saved.getOrdinaryFiles().getFirst().getLength());
            assertTrue(saved.getSubmittedAt() > 0);
            return Optional.of(new OpenListTaskInfo().setId("new-task").setState(OpenListTaskInfo.State.Failed));
        });
        Long previous = ConfigUtil.CONFIG.getOpenListDownloadRetryNumber();
        try {
            ConfigUtil.CONFIG.setOpenListDownloadRetryNumber(0L);
            assertFalse(downloader(store).download(new Ani(), new Item().setReName("E01"), "/anime", seed.toFile()));
            assertFalse(store.get("new-task").isCompleted());
            verify(api, never()).taskRetry(anyString());
        } finally { ConfigUtil.CONFIG.setOpenListDownloadRetryNumber(previous); }
    }

    @Test
    void legacyFailedTaskReconstructsPlanFromHashVerifiedTorrentCache() throws Exception {
        String previous = System.getProperty("CONFIG");
        Boolean rename = ConfigUtil.CONFIG.getRename();
        Path torrent = directory.resolve("source.torrent");
        Files.writeString(torrent, "d4:infod6:lengthi100e4:name6:01.mkv6:pieces20:00000000000000000000ee", StandardCharsets.US_ASCII);
        String hash = TorrentMetadata.from(torrent.toFile()).getHash();
        Path cache = directory.resolve("torrents/a/subscription/" + hash + ".torrent");
        Files.createDirectories(cache.getParent());
        Files.copy(torrent, cache);
        var store = store(List.of());
        store.submitted(new OpenListTaskStore.Task().setId("task").setHash(hash).setName("E01")
                .setSavePath("/anime").setStagingPath("/anime/.stage"));
        store.failed("task", "code: 10008");
        stageComplete();
        try {
            System.setProperty("CONFIG", directory.toString());
            ConfigUtil.CONFIG.setRename(true);
            downloader(store).getTorrentsInfos();
            assertTrue(store.get("task").isCompleted());
            assertEquals(100, store.get("task").getOrdinaryFiles().getFirst().getLength());
        } finally {
            if (previous == null) System.clearProperty("CONFIG"); else System.setProperty("CONFIG", previous);
            ConfigUtil.CONFIG.setRename(rename);
        }
    }
    @Test
    void legacyMojibakePlanRecoversOnlyFromUniqueExactSizedUnicodeFile() {
        String real = "Steel Ball Run：04.mkv";
        String garbled = new String(real.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        var store = store(List.of(entry(garbled, "E01.mkv", 100)));
        when(api.findFiles("/anime/.stage")).thenReturn(List.of(file("/anime/.stage", real, 100)));
        when(api.fsListChecked("/anime", true)).thenReturn(List.of(), List.of(file("/anime", "E01.mkv", 100)));
        when(api.fsBatchRename(anyList(), anyString())).thenReturn(true);
        downloader(store).getTorrentsInfos();
        assertTrue(store.get("task").isCompleted());
        assertEquals(real, new OpenListTaskStore(directory.resolve("tasks.json").toFile()).get("task").getOrdinaryFiles().getFirst().getSource());
        verify(api, never()).taskRetry(anyString());
    }

    @Test
    void ambiguousOrWrongSizedUnicodeFilesCannotRepairLegacyPlan() {
        String real = "Steel Ball Run：04.mkv";
        String garbled = new String(real.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
        var store = store(List.of(entry(garbled, "E01.mkv", 100)));
        var downloader = downloader(store);
        when(api.findFiles("/anime/.stage")).thenReturn(List.of(file("/anime/.stage", real, 99)));
        downloader.getTorrentsInfos();
        assertEquals(garbled, store.get("task").getOrdinaryFiles().getFirst().getSource());
        when(api.findFiles("/anime/.stage")).thenReturn(List.of(file("/anime/.stage/a", real, 100), file("/anime/.stage/b", real, 100)));
        downloader.getTorrentsInfos();
        assertFalse(store.get("task").isCompleted());
        assertEquals(garbled, store.get("task").getOrdinaryFiles().getFirst().getSource());
        verify(api, never()).fsBatchRename(anyList(), anyString());
    }

    @Test
    void missingRemoteTaskBacksOffAcrossRestartButStillRecoversFiles() {
        var store = store(List.of(entry("01.mkv", "E01.mkv", 100)));
        when(api.taskInfo("task")).thenThrow(new OpenListUtil.TaskMissingException("task"));
        var downloader = downloader(store);
        downloader.getTorrentsInfos();
        var restarted = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        assertTrue(restarted.get("task").getRemoteMissingUntil() > System.currentTimeMillis());
        downloader(restarted).getTorrentsInfos();
        verify(api,times(1)).taskInfo("task");
        stageComplete();
        downloader(restarted).getTorrentsInfos();
        assertTrue(restarted.get("task").isCompleted());
        verify(api,times(1)).taskInfo("task");
    }

}
