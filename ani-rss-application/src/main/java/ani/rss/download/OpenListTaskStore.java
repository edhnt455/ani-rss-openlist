package ani.rss.download;

import ani.rss.entity.OpenListTaskInfo;
import ani.rss.entity.Ani;
import cn.hutool.core.util.ObjectUtil;
import ani.rss.handle.JsonFile;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Local metadata for tasks created by Ani-RSS. OpenList does not support the
 * category and tags used by the ordinary downloader workflow, so those values
 * must survive restarts on the Ani-RSS side.
 */
public class OpenListTaskStore {
    private final JsonFile file;
    private final JsonFile stagingFile;
    private final Map<String, Task> tasks = new LinkedHashMap<>();
    private final Map<String, StagingCleanup> stagingCleanups = new LinkedHashMap<>();

    public OpenListTaskStore(File path) {
        File parent = path.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IllegalStateException("Cannot create OpenList task directory: " + parent);
        }
        file = JsonFile.getInstance(path);
        stagingFile = JsonFile.getInstance(new File(path.getPath() + ".staging.json"));
        for (StagingCleanup cleanup : stagingFile.toList(StagingCleanup.class, new ArrayList<>())) {
            if (cleanup != null && OpenListStagingCleaner.isStagingPath(cleanup.path())) {
                stagingCleanups.put(cleanup.path(), cleanup);
            }
        }
        for (Task task : file.toList(Task.class, new ArrayList<>())) {
            if (task != null && task.getId() != null) {
                tasks.put(task.getId(), task);
            }
        }
        tasks.values().forEach(this::queueStagingCleanup);
    }

    public synchronized void submitted(Task task) {
        tasks.values().removeIf(existing -> {
            boolean replace = Objects.equals(existing.getHash(), task.getHash())
                    && (!task.isManagedEpisode() || !existing.isCompleted()
                    && existing.getCollectionNotification() == null && existing.getCollectionFiles().isEmpty()
                    && Objects.equals(existing.getSavePath(), task.getSavePath()));
            if (replace) queueStagingCleanup(existing);
            return replace;
        });
        tasks.put(task.getId(), copy(task));
        save();
    }

    public synchronized Task get(String id) {
        return copy(tasks.get(id));
    }

    public synchronized List<Task> list() {
        return tasks.values().stream().map(OpenListTaskStore::copy).toList();
    }

    public synchronized void progress(String id, OpenListTaskInfo info) {
        Task task = tasks.get(id);
        if (task == null || task.isCompleted() || info == null) {
            return;
        }
        boolean changed = false;
        Double progress = info.getProgress();
        if (progress != null) {
            int value = (int) Math.clamp(progress, 0, 99);
            if (task.getProgress() != value) {
                task.setProgress(value);
                changed = true;
            }
        }
        if (info.getTotalBytes() != null && task.getSize() != info.getTotalBytes()) {
            task.setSize(info.getTotalBytes());
            changed = true;
        }
        OpenListTaskInfo.State state = info.getState();
        if (state != null && !state.name().equals(task.getState())) {
            task.setState(state.name());
            changed = true;
        }
        if (!Objects.equals(task.getError(), info.getError())) {
            task.setError(info.getError());
            changed = true;
        }
        if (changed) {
            save();
        }
    }

    public synchronized void completed(String id, List<String> files, long size) {
        Task task = require(id);
        task.setFiles(new ArrayList<>(files));
        task.setSize(size);
        task.setProgress(100);
        task.setCompleted(true);
        task.setArchivedAt(System.currentTimeMillis());
        task.setState(OpenListTaskInfo.State.Succeeded.name());
        task.setError(null);
        save();
        queueStagingCleanup(task);
    }

    public synchronized void planned(String id, List<String> files, long size) {
        planned(id, files, size, Map.of());
    }

    public synchronized void planned(String id, List<String> files, long size, Map<String, Long> fileSizes) {
        Task task = require(id);
        task.setFiles(new ArrayList<>(files));
        task.setSize(size);
        task.setFileSizes(new LinkedHashMap<>(fileSizes));
        save();
    }

    public synchronized void failed(String id, String reason) {
        Task task = tasks.get(id);
        if (task == null || task.isCompleted()) {
            return;
        }
        task.setState(OpenListTaskInfo.State.Failed.name());
        task.setError(reason);
        save();
    }

    /** Returns false when the tag was already present, preventing duplicate notifications. */
    public synchronized boolean addTag(String id, String tag) {
        Task task = require(id);
        if (task.getTags().contains(tag)) {
            return false;
        }
        task.getTags().add(tag);
        save();
        return true;
    }

    public synchronized void moved(String id, String path) {
        Task task = require(id);
        task.setSavePath(path);
        save();
    }

    public synchronized void remove(String id) {
        Task task = tasks.get(id);
        if (task != null) {
            // Persist cleanup ownership before removing the only download record.
            queueStagingCleanup(task);
            tasks.remove(id);
            save();
        }
    }

    public synchronized void stagingChecked(String id, long checkedAt, boolean cleaned) {
        Task task = require(id);
        task.setStagingCheckedAt(checkedAt);
        task.setStagingCleaned(cleaned);
        save();
        updateStagingCleanup(task.getStagingPath(), checkedAt, cleaned);
    }

    synchronized List<StagingCleanup> pendingStagingCleanups() {
        tasks.values().forEach(this::queueStagingCleanup);
        return List.copyOf(stagingCleanups.values());
    }

    synchronized boolean beginStagingCleanup(String path, long now, long interval) {
        var cleanup = stagingCleanups.get(path);
        if (cleanup == null || now - cleanup.checkedAt() < interval
                || tasks.values().stream().anyMatch(task -> !task.isCompleted()
                && Objects.equals(path, task.getStagingPath()))) {
            return false;
        }
        // Claim the attempt before API calls, including concurrent completion and polling.
        stagingCleanupChecked(path, now, false);
        return true;
    }

    synchronized void stagingCleanupChecked(String path, long checkedAt, boolean cleaned) {
        boolean changed = false;
        for (Task task : tasks.values()) {
            if (Objects.equals(path, task.getStagingPath())) {
                task.setStagingCheckedAt(checkedAt);
                task.setStagingCleaned(cleaned);
                changed = true;
            }
        }
        if (changed) save();
        updateStagingCleanup(path, checkedAt, cleaned);
    }

    private void queueStagingCleanup(Task task) {
        String path = task.getStagingPath();
        if (task.isCompleted() && !task.isStagingCleaned() && OpenListStagingCleaner.isStagingPath(path)
                && !stagingCleanups.containsKey(path)) {
            stagingCleanups.put(path, new StagingCleanup(path, task.getStagingCheckedAt()));
            stagingFile.writer(new ArrayList<>(stagingCleanups.values()));
        }
    }

    private void updateStagingCleanup(String path, long checkedAt, boolean cleaned) {
        if (!OpenListStagingCleaner.isStagingPath(path)) return;
        if (cleaned) stagingCleanups.remove(path);
        else stagingCleanups.put(path, new StagingCleanup(path, checkedAt));
        stagingFile.writer(new ArrayList<>(stagingCleanups.values()));
    }

    record StagingCleanup(String path, long checkedAt) {}

    private Task require(String id) {
        Task task = tasks.get(id);
        if (task == null) {
            throw new IllegalArgumentException("Unknown OpenList task: " + id);
        }
        return task;
    }

    private void save() {
        file.writer(new ArrayList<>(tasks.values()));
    }

    private static Task copy(Task source) {
        if (source == null) {
            return null;
        }
        return new Task()
                .setId(source.getId())
                .setHash(source.getHash())
                .setName(source.getName())
                .setCollectionNotification(ObjectUtil.clone(source.getCollectionNotification()))
                .setSavePath(source.getSavePath())
                .setStagingPath(source.getStagingPath())
                .setStagingCheckedAt(source.getStagingCheckedAt())
                .setStagingCleaned(source.isStagingCleaned())
                .setCollectionFiles(source.getCollectionFiles().stream().map(CollectionFile::copy).toList())
                .setOrdinaryFiles(source.getOrdinaryFiles().stream().map(CollectionFile::copy).toList())
                .setCollectionPlanned(source.isCollectionPlanned())
                .setSubmittedAt(source.getSubmittedAt())
                .setArchivedAt(source.getArchivedAt())
                .setManagedEpisode(source.isManagedEpisode())
                .setRemoteMissingUntil(source.getRemoteMissingUntil())
                .setRetries(source.getRetries())
                .setTags(new ArrayList<>(source.getTags()))
                .setFiles(new ArrayList<>(source.getFiles()))
                .setFileSizes(source.getFileSizes() == null ? new LinkedHashMap<>()
                        : new LinkedHashMap<>(source.getFileSizes()))
                .setSize(source.getSize())
                .setProgress(source.getProgress())
                .setState(source.getState())
                .setError(source.getError())
                .setCompleted(source.isCompleted());
    }

    public synchronized void planCollection(String id, List<CollectionFile> entries) {
        Task task = require(id);
        task.setCollectionFiles(entries.stream().map(CollectionFile::copy).toList());
        task.setCollectionPlanned(true);
        task.setFiles(entries.stream().map(CollectionFile::getTarget).toList());
        task.setSize(entries.stream().mapToLong(CollectionFile::getLength).sum());
        save();
    }

    public synchronized void ordinaryFiles(String id, List<CollectionFile> entries) {
        require(id).setOrdinaryFiles(entries.stream().map(CollectionFile::copy).toList());
        save();
    }

    public synchronized void planOrdinary(String id, List<CollectionFile> entries) {
        ordinaryFiles(id, entries);
        var sizes = new LinkedHashMap<String, Long>();
        entries.forEach(entry -> sizes.put(entry.getTarget(), entry.getLength()));
        planned(id, entries.stream().map(CollectionFile::getTarget).toList(),
                entries.stream().mapToLong(CollectionFile::getLength).sum(), sizes);
        require(id).setCollectionPlanned(true);
        save();
    }

    public synchronized void sourceNames(String id, List<CollectionFile> entries) {
        var task = require(id);
        if (task.isCollectionPlanned()) throw new IllegalStateException("Archive already planned");
        if (task.getCollectionFiles().isEmpty()) task.setOrdinaryFiles(entries.stream().map(CollectionFile::copy).toList());
        else task.setCollectionFiles(entries.stream().map(CollectionFile::copy).toList());
        save();
    }

    public synchronized void remoteMissing(String id) {
        var task = require(id);
        if (task.isCompleted()) return;
        task.setRemoteMissingUntil(System.currentTimeMillis() + 300_000L);
        task.setState(OpenListTaskInfo.State.Failed.name());
        task.setError("OpenList 远端任务已不存在，保留文件并继续核对完成状态");
        save();
    }

    public synchronized void retried(String id) {
        require(id).setRetries(require(id).getRetries() + 1);
        save();
    }

    public synchronized void manageEpisode(String id) {
        var task = require(id);
        if (!task.isManagedEpisode()) {
            task.setManagedEpisode(true);
            save();
        }
    }

    public synchronized void resetEpisodeRetry(String id) {
        var task = require(id);
        task.setRetries(0);
        task.setRemoteMissingUntil(0);
        save();
    }

    @Data
    @Accessors(chain = true)
    public static class CollectionFile {
        private String source;
        private String target;
        private long length;
        // Absolute source file path, resolved before any cloud mutation.
        private String resolvedPath;

        private CollectionFile copy() {
            return new CollectionFile().setSource(source).setTarget(target)
                    .setLength(length).setResolvedPath(resolvedPath);
        }
    }

    @Data
    @Accessors(chain = true)
    public static class Task {
        private String id;
        private String hash;
        private String name;
        private Ani collectionNotification;
        private String savePath;
        private String stagingPath;
        private long stagingCheckedAt;
        private boolean stagingCleaned;
        private List<String> tags = new ArrayList<>();
        private List<String> files = new ArrayList<>();
        private Map<String, Long> fileSizes = new LinkedHashMap<>();
        private List<CollectionFile> collectionFiles = new ArrayList<>();
        private List<CollectionFile> ordinaryFiles = new ArrayList<>();
        private boolean collectionPlanned;
        private long submittedAt;
        private long archivedAt;
        private boolean managedEpisode;
        private long retries;
        private long remoteMissingUntil;
        private long size;
        private int progress;
        private String state = OpenListTaskInfo.State.Pending.name();
        private String error;
        private boolean completed;

        public boolean inFlight() {
            return !completed && !OpenListTaskInfo.State.Failed.name().equals(state)
                    && !OpenListTaskInfo.State.Error.name().equals(state) && !OpenListTaskInfo.State.Canceled.name().equals(state);
        }
    }
}
