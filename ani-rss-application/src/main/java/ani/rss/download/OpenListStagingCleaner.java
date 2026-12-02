package ani.rss.download;

import ani.rss.util.other.OpenListUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.regex.Pattern;

/** Removes only empty, task-owned staging directories after confirmed completion. */
@Slf4j
final class OpenListStagingCleaner {
    private static final long CHECK_INTERVAL = 5 * 60_000L;
    private static final Pattern NAME = Pattern.compile(
            "\\.ani-rss-openlist-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private final OpenListUtil api;
    private final OpenListTaskStore store;

    OpenListStagingCleaner(OpenListUtil api, OpenListTaskStore store) {
        this.api = api;
        this.store = store;
    }

    boolean cleanIfEmpty(String id) {
        var task = store.get(id);
        if (task == null || !task.isCompleted() || task.isStagingCleaned()) {
            return false;
        }
        return clean(task.getStagingPath());
    }

    void cleanPending() {
        for (var cleanup : store.pendingStagingCleanups()) {
            try {
                clean(cleanup.path());
            } catch (RuntimeException error) {
                log.warn("OpenList 暂存目录清理待重试 {}: {}", cleanup.path(), error.getMessage());
            }
        }
    }

    static boolean isStagingPath(String path) {
        return path != null && path.startsWith("/") && !path.contains("/../")
                && !path.contains("/./") && !path.contains("\\")
                && NAME.matcher(path.substring(path.lastIndexOf('/') + 1)).matches();
    }

    private boolean clean(String path) {
        if (!isStagingPath(path)) return false;
        int slash = path.lastIndexOf('/');
        String name = path.substring(slash + 1);
        long now = System.currentTimeMillis();
        if (!store.beginStagingCleanup(path, now, CHECK_INTERVAL)) {
            return false;
        }
        String parent = slash == 0 ? "/" : path.substring(0, slash);
        var entries = api.fsListChecked(parent, true).stream()
                .filter(file -> name.equals(file.getName())).toList();
        if (entries.isEmpty()) {
            store.stagingCleanupChecked(path, now, true);
            return true;
        }
        if (entries.size() != 1 || !Boolean.TRUE.equals(entries.getFirst().getIsDir())) {
            return false;
        }
        // Recursive listing counts files inside nested folders, including excluded files.
        // Cloud-backed entries may disappear after their parent listing was refreshed.
        // Re-check the parent before retrying; never assume an API error means empty.
        try {
            if (!api.findFiles(path).isEmpty()) {
                return false;
            }
        } catch (RuntimeException error) {
            boolean absent = api.fsListChecked(parent, true).stream()
                    .noneMatch(file -> name.equals(file.getName()));
            if (absent) {
                store.stagingCleanupChecked(path, now, true);
                return true;
            }
            throw error;
        }
        if (!api.fsRemove(parent, List.of(name))) {
            throw new IllegalStateException("OpenList 空暂存目录清理失败: " + path);
        }
        boolean removed = api.fsListChecked(parent, true).stream()
                .noneMatch(file -> name.equals(file.getName()));
        if (removed) {
            store.stagingCleanupChecked(path, now, true);
        }
        return removed;
    }
}
