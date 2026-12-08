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
    enum Status { QUEUED, DOWNLOADING, ARCHIVED, GENERATING, STRM_READY, VERIFYING, IMPORTED, FAILED }

    static boolean completed(Episode row) {
        return row.status() == Status.STRM_READY || row.status() == Status.IMPORTED;
    }

    record Key(String subscription, int season, double number) {}

    record Notice(String id, NotificationStatusEnum status, String text) {}

    record Episode(Key key, Item item, String savePath, Status status, long startedAt, long waitingSince,
                   boolean archived, boolean overdue, boolean manualRetry, String taskId, String strm, String detail,
                   List<Notice> notices, int downloadAttempts, int strmAttempts, long attemptStartedAt, long turn,
                   String historySource, String history, int historyAttempts, String historyError) {
        Episode {
            notices = notices == null ? List.of() : List.copyOf(notices);
        }

        Episode progress(Status status, long startedAt, long waitingSince, boolean overdue,
                         boolean manualRetry, String taskId, String strm, String detail) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, history, historyAttempts, historyError);
        }

        Episode verifiedArchive() {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, true, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, history, historyAttempts, historyError);
        }

        Episode notice(Notice notice) {
            var pending = new ArrayList<>(notices);
            pending.add(notice);
            return withNotices(List.copyOf(pending));
        }

        Episode withNotices(List<Notice> pending) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, pending, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, history, historyAttempts, historyError);
        }

        Episode withTurn(long value) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, value,
                    historySource, history, historyAttempts, historyError);
        }

        Episode downloadAttempt(long now) {
            return new Episode(key, item, savePath, Status.DOWNLOADING, now, waitingSince, archived, false,
                    manualRetry, taskId, strm, null, notices, downloadAttempts + 1, strmAttempts, attemptStartedAt, turn,
                    historySource, history, historyAttempts, historyError);
        }

        Episode generationAttempt(long now, String expected) {
            return new Episode(key, item, savePath, Status.GENERATING, startedAt,
                    waitingSince > 0 ? waitingSince : now, true, false, manualRetry, taskId, expected,
                    "等待 MoviePilot 生成 STRM（第 " + (strmAttempts + 1) + "/4 次）", notices,
                    downloadAttempts, strmAttempts + 1, now, turn, historySource, history, historyAttempts, historyError);
        }

        Episode retry() {
            return new Episode(key, item, savePath, archived ? Status.ARCHIVED : Status.QUEUED, 0, 0,
                    archived, false, true, taskId, strm, null, notices, 0, 0, 0, 0, null, null, 0, null);
        }

        Episode switchDownloadPath(String path) {
            return new Episode(key, item, path, Status.QUEUED, 0, 0,
                    false, false, manualRetry, null, strm, null, notices, 0, 0, 0, turn, null, null, 0, null);
        }

        Episode needsDownload() {
            return new Episode(key, item, savePath, Status.QUEUED, 0, 0,
                    false, false, manualRetry, null, strm, null, notices, downloadAttempts, strmAttempts,
                    attemptStartedAt, turn, null, null, 0, null);
        }

        Episode historyAttempt() {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, history, historyAttempts + 1, null);
        }

        Episode rememberHistorySource(String source) {
            if (historySource != null && !historySource.isBlank()) return this;
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    source, history, historyAttempts, historyError);
        }

        Episode historyState(String state, String error) {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, state, historyAttempts, error);
        }

        Episode retryHistory() {
            return new Episode(key, item, savePath, status, startedAt, waitingSince, archived, overdue,
                    manualRetry, taskId, strm, detail, notices, downloadAttempts, strmAttempts, attemptStartedAt, turn,
                    historySource, null, 0, null);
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

    synchronized Episode get(Key key) {
        return rows.get(key);
    }

    synchronized String lastSubscription() {
        return rows.values().stream().filter(row -> row.turn() > 0)
                .max(Comparator.comparingLong(Episode::turn)).map(row -> row.key().subscription()).orElse(null);
    }

    synchronized Episode startTurn(Key key) {
        long next = rows.values().stream().mapToLong(Episode::turn).max().orElse(0) + 1;
        return update(key, row -> row.withTurn(next));
    }

    synchronized boolean archiveRecorded(String taskId) {
        var row = byTask(taskId);
        return row != null && completed(row);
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
                    && queued.startedAt() == 0 && queued.taskId() == null && queued.downloadAttempts() == 0
                    && queued.turn() == 0 && !queued.manualRetry()) {
                changed.put(key, new Episode(key, item, path, Status.QUEUED, 0, 0,
                        false, false, false, null, null, queued == null ? null : queued.detail(),
                        queued == null ? List.of() : queued.notices(), 0, 0, 0, 0,
                        queued == null ? null : queued.historySource(), queued == null ? null : queued.history(),
                        queued == null ? 0 : queued.historyAttempts(), queued == null ? null : queued.historyError()));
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
