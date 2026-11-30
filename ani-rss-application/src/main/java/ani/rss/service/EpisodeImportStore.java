package ani.rss.service;

import ani.rss.entity.Item;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.handle.JsonFile;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

final class EpisodeImportStore {
    static final String FILE = "openlist-episodes.json";
    enum Status { QUEUED, DOWNLOADING, ARCHIVED, STRM_READY, VERIFYING, IMPORTED, FAILED }

    record Key(String subscription, int season, double number) {}

    record Notice(String id, NotificationStatusEnum status, String text) {}

    record Episode(Key key, Item item, String savePath, Status status, long startedAt, long waitingSince,
                   boolean archived, boolean overdue, boolean manualRetry, String taskId, String strm, String detail,
                   List<Notice> notices) {
        Episode progress(Status status, long startedAt, long waitingSince, boolean overdue,
                         boolean manualRetry, String taskId, String strm, String detail) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices);
        }

        Episode verifiedArchive() {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, true, overdue,
                    manualRetry, taskId, strm, detail, notices);
        }

        Episode notice(Notice notice) {
            var pending = new ArrayList<>(notices);
            pending.add(notice);
            return withNotices(List.copyOf(pending));
        }

        Episode withNotices(List<Notice> pending) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, pending);
        }
    }

    private final JsonFile file;
    private final Map<Key, Episode> rows = new LinkedHashMap<>();

    EpisodeImportStore(File path) {
        file = JsonFile.getInstance(path);
        file.toList(Episode.class, List.of()).forEach(row -> rows.put(row.key(), row));
    }

    synchronized List<Episode> list(String id, int season) {
        return rows.values().stream()
                .filter(row -> row.key().subscription().equals(id) && row.key().season() == season)
                .sorted(Comparator.comparingDouble(row -> row.key().number())).toList();
    }

    synchronized boolean archiveRecorded(String taskId) {
        var row = byTask(taskId);
        return row != null && (row.archived() || row.status() == Status.IMPORTED);
    }

    synchronized Episode byTask(String taskId) {
        return rows.values().stream().filter(row -> taskId.equals(row.taskId())).findFirst().orElse(null);
    }

    synchronized void discover(String id, int season, String path, List<Item> items) {
        var changed = new LinkedHashMap<>(rows);
        for (Item item : items) {
            var key = new Key(id, season, item.getEpisode());
            Episode queued = changed.get(key);
            if (queued == null || queued.status() == Status.QUEUED
                    && queued.startedAt() == 0 && queued.taskId() == null && !queued.manualRetry()) {
                changed.put(key, new Episode(key, item, path, Status.QUEUED, 0, 0,
                        false, false, false, null, null, queued == null ? null : queued.detail(),
                        queued == null ? List.of() : queued.notices()));
            }
        }
        commit(changed);
    }

    synchronized Episode update(Key key, Function<Episode, Episode> change) {
        var before = rows.get(key);
        if (before == null) return null;
        var after = change.apply(before);
        if (!Objects.equals(before, after)) {
            var changed = new LinkedHashMap<>(rows);
            changed.put(key, after);
            commit(changed);
        }
        return after;
    }

    private void commit(Map<Key, Episode> changed) {
        if (changed.equals(rows)) return;
        file.writer(new ArrayList<>(changed.values()));
        rows.clear();
        rows.putAll(changed);
    }
}
