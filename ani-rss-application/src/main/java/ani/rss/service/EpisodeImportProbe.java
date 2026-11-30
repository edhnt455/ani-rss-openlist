package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.EmbyViews;
import ani.rss.entity.Item;
import ani.rss.enums.StringEnum;
import ani.rss.util.basic.HttpReq;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class EpisodeImportProbe {
    private static final Pattern EPISODE = Pattern.compile(StringEnum.SEASON_REG + "(?!\\d|\\.\\d)");
    private static final Pattern SEASON_DIR = Pattern.compile("(?i)Season[ _-]+0*(\\d+)");
    private static final Pattern YEAR_SUFFIX = Pattern.compile("^(.*?)\\s*[(]((?:19|20)\\d{2})[)]$");
    private static final Pattern PROVIDER_SUFFIX = Pattern.compile("\\s*\\[tmdbid=\\d+\\]$", Pattern.CASE_INSENSITIVE);

    record Strm(String relativePath, String problem) {
        static Strm missing() {
            return new Strm(null, null);
        }
    }

    static boolean episodeMatches(String name, int season, double episode) {
        var matcher = EPISODE.matcher(name);
        return matcher.find() && Double.parseDouble(matcher.group(1)) == season
                && Double.parseDouble(matcher.group(2)) == episode && !matcher.find();
    }

    static boolean archiveMatches(String name, Ani ani, Item item) {
        String stem = FileUtil.mainName(name);
        if (stem.equalsIgnoreCase(item.getReName())) return true;
        var tag = EPISODE.matcher(stem);
        if (!episodeMatches(stem, ani.getSeason(), item.getEpisode()) || !tag.find()) return false;
        String title = stem.substring(0, tag.start()).replaceFirst("^\\[[^]]+]\\s*", "")
                .replaceFirst("[\\s_-]+$", "");
        return matchesSeries(title, ani);
    }

    static Strm findStrm(Config config, Ani ani, double episode) throws IOException {
        Path root = strmRoot(config);
        List<Path> series;
        try (var children = Files.list(root)) {
            series = children.filter(p -> matchesSeries(p.getFileName().toString(), ani))
                    .filter(Files::isDirectory).toList();
        }
        List<String> matches = new ArrayList<>();
        for (Path directory : series) {
            try (var files = Files.find(directory, 2, (path, attrs) -> attrs.isRegularFile()
                    && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".strm"))) {
                for (Path path : files.toList()) {
                    Path relative = root.relativize(path);
                    String name = relative.toString().replace('\\', '/');
                    var tag = EPISODE.matcher(path.getFileName().toString());
                    if (!tag.find() || Double.parseDouble(tag.group(2)) != episode) continue;
                    double namedSeason = Double.parseDouble(tag.group(1));
                    var season = relative.getNameCount() == 3
                            ? SEASON_DIR.matcher(relative.getName(1).toString()) : null;
                    double folderSeason = season != null && season.matches() ? Double.parseDouble(season.group(1)) : namedSeason;
                    if (namedSeason != ani.getSeason() && folderSeason != ani.getSeason()) continue;
                    if (folderSeason != namedSeason || tag.find()) {
                        return new Strm(null, "STRM 季目录与文件名不一致 · " + name);
                    }
                    if (Files.size(path) == 0) {
                        return new Strm(null, "STRM 文件为空 · " + name);
                    }
                    matches.add(name);
                }
            }
        }
        if (matches.size() > 1) {
            return new Strm(null, "存在多份同集 STRM · " + String.join("、", matches));
        }
        return matches.isEmpty() ? Strm.missing() : new Strm(matches.getFirst(), null);
    }

    private static boolean matchesSeries(String directory, Ani ani) {
        String title = PROVIDER_SUFFIX.matcher(ani.getTitle().strip()).replaceFirst("");
        String name = PROVIDER_SUFFIX.matcher(directory.strip()).replaceFirst("");
        if (name.equalsIgnoreCase(title)) return true;
        var candidate = YEAR_SUFFIX.matcher(name);
        if (!candidate.matches()) return false;
        var explicit = YEAR_SUFFIX.matcher(title);
        if (explicit.matches()) return false; // A title with an explicit year requires that year.
        Set<String> years = new HashSet<>();
        if (ani.getReleaseDate() != null) years.add(String.valueOf(DateUtil.year(ani.getReleaseDate())));
        if (ani.getTmdb() != null && ani.getTmdb().getDate() != null) {
            years.add(String.valueOf(DateUtil.year(ani.getTmdb().getDate())));
        }
        return candidate.group(1).strip().equalsIgnoreCase(title) && years.contains(candidate.group(2));
    }

    static Path strmRoot(Config config) {
        Path root = Path.of(StrUtil.nullToEmpty(config.getOpenListStrmRoot()).strip()).normalize();
        if (!root.isAbsolute() || !Files.isDirectory(root) || !Files.isReadable(root)) {
            throw new IllegalArgumentException("Ani-RSS 无法读取 STRM 根目录，请检查只读挂载和权限");
        }
        return root;
    }

    static List<EmbyViews> libraries(Config config) {
        return GsonStatic.fromJsonList(items(config, "/Library/MediaFolders", Map.of()), EmbyViews.class);
    }

    static boolean imported(Config config, Ani ani, double episode, String relative) {
        String library = config.getEmbyImportLibraryId();
        if (StrUtil.hasBlank(library, config.getEmbyImportStrmRoot())) {
            throw new IllegalArgumentException("请设置 Emby 动漫媒体库和 Emby 内的 STRM 根目录");
        }
        String root = normalizedPath(config.getEmbyImportStrmRoot()).replaceFirst("/+$", "");
        String target = root + "/" + relative;
        String seriesPath = root + "/" + relative.substring(0, relative.indexOf('/'));
        var episodes = items(config, "/Items", Map.of(
                "ParentId", library, "Recursive", true, "IncludeItemTypes", "Episode",
                "Path", config.getEmbyImportStrmRoot().contains("\\") ? target.replace('/', '\\') : target,
                "Fields", "Path", "EnableTotalRecordCount", false));
        for (var element : episodes) {
            var item = element.getAsJsonObject();
            if (!value(item, "Type").equalsIgnoreCase("Episode")
                    || value(item, "LocationType").equalsIgnoreCase("Virtual")
                    || !normalizedPath(value(item, "Path")).equals(target)
                    || number(item, "ParentIndexNumber") != ani.getSeason() || number(item, "IndexNumber") != episode) {
                continue;
            }
            String seriesId = value(item, "SeriesId");
            if (seriesId.isBlank()) continue;
            var series = items(config, "/Items", Map.of(
                    "ParentId", library, "Recursive", true, "IncludeItemTypes", "Series",
                    "Ids", seriesId, "Fields", "Path,ProviderIds", "EnableTotalRecordCount", false));
            for (var show : series) {
                var details = show.getAsJsonObject();
                if (seriesId.equals(value(details, "Id")) && value(details, "Type").equalsIgnoreCase("Series")
                        && normalizedPath(value(details, "Path")).replaceFirst("/+$", "").equals(seriesPath)
                        && matchesProvider(details, ani)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean matchesProvider(JsonObject series, Ani ani) {
        if (ani.getTmdb() == null || StrUtil.isBlank(ani.getTmdb().getId())
                || !(series.get("ProviderIds") instanceof JsonObject ids)) return true;
        return ids.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase("Tmdb"))
                .filter(entry -> !entry.getValue().isJsonNull())
                .allMatch(entry -> ani.getTmdb().getId().equals(entry.getValue().getAsString()));
    }

    private static JsonArray items(Config config, String path, Map<String, Object> params) {
        String host = StrUtil.nullToEmpty(config.getEmbyImportHost()).strip().replaceFirst("/+$", "");
        String key = config.getEmbyImportApiKey();
        if (StrUtil.hasBlank(host, key)) throw new IllegalArgumentException("请设置 Emby 地址和 API 密钥");
        URI address = URI.create(host);
        if (!("http".equalsIgnoreCase(address.getScheme()) || "https".equalsIgnoreCase(address.getScheme()))
                || address.getHost() == null
                || address.getUserInfo() != null || address.getQuery() != null || address.getFragment() != null) {
            throw new IllegalArgumentException("请输入有效的 Emby HTTP 或 HTTPS 地址");
        }
        if (!host.toLowerCase(Locale.ROOT).endsWith("/emby")) host += "/emby";
        return HttpReq.get(host + path).setFollowRedirects(false)
                .header("X-Emby-Token", key).form(params)
                .thenFunction(response -> {
                    if (!response.isOk()) throw new IllegalStateException("Emby API 返回 HTTP " + response.getStatus());
                    var body = GsonStatic.GSON.fromJson(response.body(), JsonObject.class);
                    if (body == null || !body.has("Items") || !body.get("Items").isJsonArray()) {
                        throw new IllegalStateException("Emby API 响应缺少 Items");
                    }
                    return body.getAsJsonArray("Items");
                });
    }

    private static String normalizedPath(String path) {
        return path.strip().replace('\\', '/');
    }

    private static String value(JsonObject item, String key) {
        var value = item.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static double number(JsonObject item, String key) {
        String value = value(item, key);
        return value.isEmpty() ? Double.NaN : Double.parseDouble(value);
    }
}
