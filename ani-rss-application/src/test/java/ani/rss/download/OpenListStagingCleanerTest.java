package ani.rss.download;

import ani.rss.entity.OpenListFileInfo;
import ani.rss.entity.OpenListTaskInfo;
import ani.rss.util.other.OpenListUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpenListStagingCleanerTest {
    private static final String NAME = ".ani-rss-openlist-12345678-1234-1234-1234-123456789abc";
    @TempDir Path directory;
    private final OpenListUtil api = mock(OpenListUtil.class);

    private OpenListTaskStore store(String stage, boolean completed) {
        var store = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        store.submitted(new OpenListTaskStore.Task().setId("task").setHash("hash")
                .setSavePath("/new-archive").setStagingPath(stage));
        if (completed) {
            store.completed("task", List.of("E01.mkv"), 100);
        }
        return store;
    }

    private void stageExists(String parent) {
        when(api.fsListChecked(parent, true)).thenReturn(List.of(
                new OpenListFileInfo().setName(NAME).setIsDir(true)));
    }

    @Test
    void completedHistoricalTaskRemovesEmptyTreeFromOriginalParentAndPersistsCleanup() {
        var store = store("/old-archive/" + NAME, true);
        stageExists("/old-archive");
        when(api.fsListChecked("/old-archive", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)), List.of());
        when(api.findFiles("/old-archive/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/old-archive", List.of(NAME))).thenReturn(true);
        var cleaner = new OpenListStagingCleaner(api, store);
        assertTrue(cleaner.cleanIfEmpty("task"));
        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        assertTrue(restored.get("task").isStagingCleaned());
        assertFalse(new OpenListStagingCleaner(api, restored).cleanIfEmpty("task"));
        verify(api, times(1)).fsRemove("/old-archive", List.of(NAME));
        verify(api, never()).fsListChecked("/new-archive", true);
    }

    @Test
    void excludedOrNestedFilesArePreservedAndChecksAreThrottled() {
        var store = store("/anime/" + NAME, true);
        stageExists("/anime");
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of(
                new OpenListFileInfo().setPath("/anime/" + NAME + "/Pack")
                        .setName("excluded.mkv").setSize(100L).setIsDir(false)));
        var cleaner = new OpenListStagingCleaner(api, store);
        assertFalse(cleaner.cleanIfEmpty("task"));
        assertFalse(cleaner.cleanIfEmpty("task"));
        assertFalse(store.get("task").isStagingCleaned());
        verify(api, times(1)).findFiles(anyString());
        verify(api, never()).fsRemove(anyString(), anyList());
    }

    @Test
    void completedRootDirectoryTaskUsesRootParent() {
        var store = store("/" + NAME, true);
        stageExists("/");
        when(api.fsListChecked("/", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)), List.of());
        when(api.findFiles("/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/", List.of(NAME))).thenReturn(true);
        assertTrue(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        verify(api).fsRemove("/", List.of(NAME));
    }

    @Test
    void unfinishedTaskNeverRemovesItsStagingDirectory() {
        var store = store("/anime/" + NAME, false);
        assertFalse(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        verifyNoInteractions(api);
    }

    @Test
    void unrelatedDirectoryIsNeverRemovedEvenForCompletedTask() {
        var store = store("/anime/Season 1", true);
        assertFalse(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        verifyNoInteractions(api);
    }

    @Test
    void failedListDoesNotLookLikeEmptyDirectoryOrRevertCompletion() {
        var store = store("/anime/" + NAME, true);
        when(api.fsListChecked("/anime", true)).thenThrow(new IllegalStateException("network unavailable"));
        var cleaner = new OpenListStagingCleaner(api, store);
        assertThrows(IllegalStateException.class, () -> cleaner.cleanIfEmpty("task"));
        assertTrue(store.get("task").isCompleted());
        assertFalse(store.get("task").isStagingCleaned());
        assertFalse(cleaner.cleanIfEmpty("task"));
        verify(api, never()).fsRemove(anyString(), anyList());
    }

    @Test
    void failedRemovalCanRetryWithoutLosingCompletion() {
        var store = store("/anime/" + NAME, true);
        stageExists("/anime");
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/anime", List.of(NAME))).thenReturn(false, true);
        var folder = List.of(new OpenListFileInfo().setName(NAME).setIsDir(true));
        when(api.fsListChecked("/anime", true)).thenReturn(folder, folder, List.of());
        var cleaner = new OpenListStagingCleaner(api, store);
        assertThrows(IllegalStateException.class, () -> cleaner.cleanIfEmpty("task"));
        assertFalse(store.get("task").isStagingCleaned());
        assertTrue(store.get("task").isCompleted());
        store.stagingChecked("task", 0, false);
        assertTrue(cleaner.cleanIfEmpty("task"));
        verify(api, times(2)).fsRemove("/anime", List.of(NAME));
    }

    @Test
    void disappearingStagingDirectoryIsConfirmedFromParentAfterRecursiveListError() {
        var store = store("/anime/" + NAME, true);
        when(api.fsListChecked("/anime", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)),
                List.of());
        when(api.findFiles("/anime/" + NAME))
                .thenThrow(new IllegalStateException("OpenList fs/list: object not found"));
        assertTrue(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        assertTrue(store.get("task").isStagingCleaned());
        verify(api, never()).fsRemove(anyString(), anyList());
    }

    @Test
    void recursiveListErrorWithStagingStillVisibleMustRemainRetryable() {
        var store = store("/anime/" + NAME, true);
        stageExists("/anime");
        when(api.findFiles("/anime/" + NAME))
                .thenThrow(new IllegalStateException("OpenList fs/list: object not found"));
        assertThrows(IllegalStateException.class,
                () -> new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        assertFalse(store.get("task").isStagingCleaned());
        verify(api, never()).fsRemove(anyString(), anyList());
    }

    @Test
    void alreadyAbsentDirectoryIsRecordedWithoutDeleteRequest() {
        var store = store("/anime/" + NAME, true);
        when(api.fsListChecked("/anime", true)).thenReturn(List.of());
        assertTrue(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        assertTrue(store.get("task").isStagingCleaned());
        verify(api, never()).findFiles(anyString());
        verify(api, never()).fsRemove(anyString(), anyList());
    }

    @Test
    void acceptedDeletionMustBeConfirmedBeforeRecordingCleanup() {
        var store = store("/anime/" + NAME, true);
        stageExists("/anime");
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/anime", List.of(NAME))).thenReturn(true);
        assertFalse(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        assertFalse(store.get("task").isStagingCleaned());
        assertEquals(1, store.pendingStagingCleanups().size());
    }

    @Test
    void failedCleanupSurvivesTaskDeletionAndRestartEvenWithAnEmptyDownloadList() {
        var store = store("/anime/" + NAME, true);
        stageExists("/anime");
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/anime", List.of(NAME))).thenReturn(false, true);
        var cleaner = new OpenListStagingCleaner(api, store);
        assertThrows(IllegalStateException.class, () -> cleaner.cleanIfEmpty("task"));
        // Advance the persisted retry window without sleeping.
        store.stagingChecked("task", System.currentTimeMillis() - 300_001L, false);
        when(api.taskDoneList()).thenReturn(List.of(new OpenListTaskInfo()
                .setId("task").setState(OpenListTaskInfo.State.Succeeded)));
        when(api.taskDelete("task")).thenReturn(true);
        assertTrue(new OpenListTaskDeletion(api, store).delete("task"));

        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        assertNull(restored.get("task"));
        var folder = List.of(new OpenListFileInfo().setName(NAME).setIsDir(true));
        when(api.fsListChecked("/anime", true)).thenReturn(folder, List.of());
        var downloader = mock(OpenList.class, CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(downloader, "openListUtil", api);
        ReflectionTestUtils.setField(downloader, "taskStore", restored);
        assertTrue(downloader.getTorrentsInfos().isEmpty());
        verify(api, times(2)).fsRemove("/anime", List.of(NAME));
        clearInvocations(api);
        downloader.getTorrentsInfos();
        verifyNoInteractions(api);
    }

    @Test
    void removedTasksKeepNestedFilesAndRetryWindowAcrossRestartUntilTheyBecomeEmpty() {
        String path = "/anime/" + NAME;
        var store = store(path, true);
        stageExists("/anime");
        when(api.findFiles(path)).thenReturn(List.of(new OpenListFileInfo()
                .setPath(path + "/Pack").setName("excluded.mkv").setIsDir(false).setSize(100L)));
        assertFalse(new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
        store.remove("task");

        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        assertTrue(restored.list().isEmpty());
        assertEquals(1, restored.pendingStagingCleanups().size());
        clearInvocations(api);
        new OpenListStagingCleaner(api, restored).cleanPending();
        verifyNoInteractions(api);

        restored.stagingCleanupChecked(path, 0, false);
        new OpenListStagingCleaner(api, restored).cleanPending();
        verify(api, never()).fsRemove(anyString(), anyList());
        assertEquals(1, restored.pendingStagingCleanups().size());

        restored.stagingCleanupChecked(path, 0, false);
        when(api.findFiles(path)).thenReturn(List.of());
        when(api.fsListChecked("/anime", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)), List.of());
        when(api.fsRemove("/anime", List.of(NAME))).thenReturn(true);
        new OpenListStagingCleaner(api, restored).cleanPending();
        assertTrue(new OpenListTaskStore(directory.resolve("tasks.json").toFile()).pendingStagingCleanups().isEmpty());
        verify(api).fsRemove("/anime", List.of(NAME));
    }

    @Test
    void oneCleanupApiFailureDoesNotBlockOtherRemovedTasksOrEraseItsRetry() {
        var store = store("/unavailable/" + NAME, true);
        store.submitted(new OpenListTaskStore.Task().setId("other").setHash("other")
                .setSavePath("/anime").setStagingPath("/anime/" + NAME));
        store.completed("other", List.of("E02.mkv"), 100);
        store.remove("task");
        store.remove("other");
        when(api.fsListChecked("/unavailable", true)).thenThrow(new IllegalStateException("permission denied"));
        when(api.fsListChecked("/anime", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)), List.of());
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of());
        when(api.fsRemove("/anime", List.of(NAME))).thenReturn(true);

        assertDoesNotThrow(() -> new OpenListStagingCleaner(api, store).cleanPending());
        assertEquals(List.of("/unavailable/" + NAME), store.pendingStagingCleanups().stream()
                .map(OpenListTaskStore.StagingCleanup::path).toList());
        verify(api).fsRemove("/anime", List.of(NAME));
        clearInvocations(api);
        var restored = new OpenListTaskStore(directory.resolve("tasks.json").toFile());
        new OpenListStagingCleaner(api, restored).cleanPending();
        verifyNoInteractions(api);
    }

    @Test
    void simultaneousCompletionAndPollingDeleteTheDirectoryOnlyOnce() throws Exception {
        var store = store("/anime/" + NAME, true);
        when(api.fsListChecked("/anime", true)).thenReturn(
                List.of(new OpenListFileInfo().setName(NAME).setIsDir(true)), List.of());
        when(api.findFiles("/anime/" + NAME)).thenReturn(List.of());
        var deleting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(api.fsRemove("/anime", List.of(NAME))).thenAnswer(call -> {
            deleting.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return true;
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var completion = workers.submit(() -> new OpenListStagingCleaner(api, store).cleanIfEmpty("task"));
            try {
                assertTrue(deleting.await(5, TimeUnit.SECONDS));
                var polling = workers.submit(() -> new OpenListStagingCleaner(api, store).cleanPending());
                polling.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertTrue(completion.get(5, TimeUnit.SECONDS));
        }
        verify(api, times(1)).fsRemove("/anime", List.of(NAME));
        assertTrue(store.get("task").isStagingCleaned());
        assertTrue(store.pendingStagingCleanups().isEmpty());
    }
}
