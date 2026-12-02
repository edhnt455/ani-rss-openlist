package ani.rss.download;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.OpenListTaskInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OpenListTaskStoreTest {
    private static final String STAGE = "/anime/.ani-rss-openlist-12345678-1234-1234-1234-123456789abc";
    @TempDir
    Path directory;

    @Test
    void currentOpenListTaskResponseKeepsFractionalProgressAndLongByteCount() {
        OpenListTaskInfo info = GsonStatic.fromJson("""
                {"id":"task-1","state":1,"progress":37.5,"total_bytes":5368709120}
                """, OpenListTaskInfo.class);
        assertEquals(OpenListTaskInfo.State.Running, info.getState());
        assertEquals(37.5, info.getProgress());
        assertEquals(5_368_709_120L, info.getTotalBytes());
    }

    @Test
    void taskMetadataSurvivesRestartAndTagsAreIdempotent() {
        File path = directory.resolve("cache/openlist-tasks.json").toFile();
        OpenListTaskStore store = new OpenListTaskStore(path);
        store.submitted(new OpenListTaskStore.Task()
                .setId("task-1").setHash("hash-1").setName("Episode 1")
                .setSavePath("/anime").setStagingPath("/anime/.stage")
                .setTags(List.of("ani-rss")));
        OpenListTaskInfo progress = new OpenListTaskInfo()
                .setState(OpenListTaskInfo.State.Running).setProgress(37.5)
                .setTotalBytes(5_368_709_120L);
        store.progress("task-1", progress);
        assertTrue(store.addTag("task-1", "RENAME"));
        assertFalse(store.addTag("task-1", "RENAME"));

        OpenListTaskStore restored = new OpenListTaskStore(path);
        assertEquals(37, restored.get("task-1").getProgress());
        assertEquals(5_368_709_120L, restored.get("task-1").getSize());
        assertEquals(List.of("ani-rss", "RENAME"), restored.get("task-1").getTags());
        restored.completed("task-1", List.of("Episode 1.mkv"), 123L);
        assertTrue(new OpenListTaskStore(path).get("task-1").isCompleted());
    }

    @Test
    void replacedCompletedTaskKeepsItsCleanupAndActiveTasksAreNeverQueued() {
        File path = directory.resolve("tasks.json").toFile();
        var store = new OpenListTaskStore(path);
        store.submitted(new OpenListTaskStore.Task().setId("old").setHash("hash")
                .setSavePath("/anime").setStagingPath(STAGE));
        assertTrue(store.pendingStagingCleanups().isEmpty());
        store.completed("old", List.of("E01.mkv"), 100);
        store.submitted(new OpenListTaskStore.Task().setId("new").setHash("hash")
                .setSavePath("/anime").setStagingPath(STAGE.replace("12345678-", "87654321-")));

        var restored = new OpenListTaskStore(path);
        assertNull(restored.get("old"));
        assertEquals(List.of("new"), restored.list().stream().map(OpenListTaskStore.Task::getId).toList());
        assertEquals(List.of(STAGE), restored.pendingStagingCleanups().stream()
                .map(OpenListTaskStore.StagingCleanup::path).toList());
        restored.remove("new");
        assertEquals(1, new OpenListTaskStore(path).pendingStagingCleanups().size());
    }

    @Test
    void historicalCompletedTasksRebuildCleanupQueueAndCleanedTasksNeverReturn() throws Exception {
        File path = directory.resolve("tasks.json").toFile();
        var store = new OpenListTaskStore(path);
        store.submitted(new OpenListTaskStore.Task().setId("task").setHash("hash")
                .setSavePath("/anime").setStagingPath(STAGE));
        store.completed("task", List.of("E01.mkv"), 100);
        Files.delete(Path.of(path + ".staging.json"));

        var restored = new OpenListTaskStore(path);
        assertEquals(List.of(STAGE), restored.pendingStagingCleanups().stream()
                .map(OpenListTaskStore.StagingCleanup::path).toList());
        restored.stagingChecked("task", System.currentTimeMillis(), true);
        restored.remove("task");
        assertTrue(new OpenListTaskStore(path).pendingStagingCleanups().isEmpty());
    }

}
