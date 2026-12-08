package ani.rss.service;

import ani.rss.commons.ExceptionUtils;
import ani.rss.commons.FileUtils;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.Config;
import ani.rss.entity.OpenListFileInfo;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class MoviePilotStrmClient {
    private final HttpClient http;

    public MoviePilotStrmClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    MoviePilotStrmClient(HttpClient http) {
        this.http = http;
    }

    record Plan(List<Map<String, Object>> files, List<String> strms) {}

    /**
     * 已完成的外部移动。目标是 115 上的视频，源是归档前的暂存路径；暂存文件已经移走。
     * MoviePilot v3 只在严格查询确认源不存在、目标存在时接受 move。
     */
    public record TransferHistory(String storage, String source, String destination, String type, String title,
                                  String year, String mediaId, String seasons, String episodes) {}

    public static final class UnsupportedHistory extends IllegalStateException {
        public UnsupportedHistory() {
            super("当前 MoviePilot 没有整理记录登记接口");
        }
    }

    static final String DEFAULT_STORAGE = "115网盘Plus";

    static int timeoutMinutes(Config config) {
        return Math.clamp(config.getOpenListImportTimeoutMinutes() == null
                ? 30 : config.getOpenListImportTimeoutMinutes(), 1, 1440);
    }

    static String cloudPath(String value) {
        if (value == null || !value.startsWith("/") || value.contains("\\")
                || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("网盘路径必须是以 / 开头的绝对路径");
        }
        for (String part : value.split("/")) {
            if (part.equals(".") || part.equals("..")) throw new IllegalArgumentException("网盘路径不能包含 . 或 ..");
        }
        String path = value.replaceAll("/+", "/").replaceFirst("/+$", "");
        return path.isEmpty() ? "/" : path;
    }

    static Path strmPath(Config config, String relative) {
        Path root = EpisodeImportProbe.strmRoot(config);
        Path target = root.resolve(relative).normalize();
        if (Path.of(relative).isAbsolute() || !target.startsWith(root) || target.equals(root)) {
            throw new IllegalArgumentException("STRM 文件不在配置的输出目录内");
        }
        return target;
    }

    static boolean containsCloudDirectory(Config config, String path) {
        String root = cloudPath(config.getOpenListStrmCloudRoot());
        try {
            String directory = cloudPath(path);
            return root.equals("/") || directory.equals(root) || directory.startsWith(root + "/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static String outsideCloudRoot(Config config, String directory) {
        return "目录「" + directory + "」不在 OpenList 媒体根目录「" + config.getOpenListStrmCloudRoot() + "」下";
    }

    /**
     * OpenList 的保存位置只写媒体根目录后面的部分，解析时始终接上当前媒体根目录。
     */
    static String withMediaRoot(Config config, String template) {
        if (!"OpenList".equals(config.getDownloadToolType()) || template == null || template.isBlank()) return template;
        String root;
        try {
            root = cloudPath(config.getOpenListStrmCloudRoot());
        } catch (IllegalArgumentException e) {
            return template;
        }
        if (root.equals("/")) return template;
        String path = template.replace('\\', '/').strip();
        return root + (path.startsWith("/") ? path : "/" + path);
    }

    static Plan plan(Config config, List<OpenListFileInfo> files) {
        String sourceRoot = cloudPath(config.getOpenListStrmCloudRoot());
        String panRoot = cloudPath(config.getMoviePilotPanRoot());
        String prefix = sourceRoot.equals("/") ? "/" : sourceRoot + "/";
        String panPrefix = panRoot.equals("/") ? "/" : panRoot + "/";
        Path localRoot = EpisodeImportProbe.strmRoot(config);
        List<Map<String, Object>> payload = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        for (var file : files) {
            if (!FileUtils.isVideoFormat(file.getName())) continue;
            String source = cloudPath(file.getPath() + "/" + file.getName());
            if (!source.startsWith(prefix)) {
                throw new IllegalArgumentException(outsideCloudRoot(config, file.getPath()));
            }
            String relative = source.substring(prefix.length());
            String target = relative.substring(0, relative.lastIndexOf('.') + 1) + "strm";
            strmPath(config, target);
            if (targets.contains(target)) throw new IllegalArgumentException("多个媒体文件对应同一个 STRM 路径");
            targets.add(target);
            payload.add(Map.of("name", file.getName(), "pan_path", panPrefix + relative,
                    "local_path", localRoot.toString(), "pan_media_path", panRoot,
                    "scrape_metadata", true, "media_server_refresh", true));
        }
        if (payload.isEmpty()) throw new IllegalArgumentException("未找到已核验的视频文件");
        if (payload.size() != 1) {
            throw new IllegalArgumentException("本集对应多个视频文件 · " + String.join("、", targets.stream().limit(3).toList()));
        }
        return new Plan(List.copyOf(payload), List.copyOf(targets));
    }

    static String storageName(Config config) {
        String value = config.getMoviePilotStorage() == null ? "" : config.getMoviePilotStorage().strip();
        if (value.isEmpty()) return DEFAULT_STORAGE;
        if (value.length() > 64 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("MoviePilot 115 存储名无效");
        }
        return value;
    }

    /**
     * 把 OpenList 绝对路径换成 115 路径。整理记录的目标必须是网盘路径，不能是 /115 前缀或本地 STRM。
     */
    static String panPath(Config config, String openListPath) {
        String sourceRoot = cloudPath(config.getOpenListStrmCloudRoot());
        String panRoot = cloudPath(config.getMoviePilotPanRoot());
        String path = cloudPath(openListPath);
        if (!(sourceRoot.equals("/") || path.equals(sourceRoot) || path.startsWith(sourceRoot + "/"))) {
            throw new IllegalArgumentException(outsideCloudRoot(config, openListPath));
        }
        String relative = sourceRoot.equals("/") ? path.substring(1)
                : path.equals(sourceRoot) ? "" : path.substring(sourceRoot.length() + 1);
        if (relative.isEmpty()) return panRoot;
        return (panRoot.equals("/") ? "/" : panRoot + "/") + relative;
    }

    static String historySource(Config config, String destination, String stagingDirectory, String fileName) {
        if (stagingDirectory != null && !stagingDirectory.isBlank()) {
            try {
                String directory = cloudPath(stagingDirectory);
                String staging = panPath(config, directory.equals("/") ? "/" + fileName : directory + "/" + fileName);
                if (!staging.equals(destination)) return staging;
            } catch (IllegalArgumentException ignored) {
                // 暂存目录不在当前网盘根下时，改用同目录下不会与成片重合的缺失路径。
            }
        }
        int slash = destination.lastIndexOf('/');
        String parent = slash > 0 ? destination.substring(0, slash) : "";
        return parent + "/.ani-rss-openlist-source/" + fileName;
    }

    static TransferHistory transferHistory(Config config, String existingSource, String stagingDirectory, Plan plan,
                                           String title, String year, String mediaId, boolean movie, int season, double episode) {
        Map<String, Object> file = plan.files().getFirst();
        String destination = String.valueOf(file.get("pan_path"));
        String fileName = String.valueOf(file.get("name"));
        String source = existingSource != null && !existingSource.isBlank()
                ? existingSource : historySource(config, destination, stagingDirectory, fileName);
        if (source.equals(destination)) throw new IllegalArgumentException("整理记录的源路径和目标路径不能相同");
        String kind = movie ? "电影" : "电视剧";
        String seasons = movie ? null : seasonCode(season);
        String episodes = movie ? null : episodeCode(episode);
        String normalizedYear = historyYear(year);
        return new TransferHistory(storageName(config), source, destination, kind, historyTitle(title),
                normalizedYear, historyMediaId(mediaId), seasons, episodes);
    }

    private static String seasonCode(int season) {
        if (season < 0 || season > 9999) throw new IllegalArgumentException("季号无法登记为 MoviePilot 整理记录");
        return "S" + (season < 10 ? "0" + season : Integer.toString(season));
    }

    private static String episodeCode(double episode) {
        if (episode < 1 || episode > 9999 || episode != Math.rint(episode)) {
            throw new IllegalArgumentException("集号无法登记为 MoviePilot 整理记录，需要 E01 这种整数集");
        }
        int value = (int) episode;
        return "E" + (value < 10 ? "0" + value : Integer.toString(value));
    }

    private static String historyTitle(String title) {
        if (title == null) throw new IllegalArgumentException("缺少标题，无法登记 MoviePilot 整理记录");
        String value = title.strip();
        if (value.isEmpty() || value.length() > 512 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("标题无法登记为 MoviePilot 整理记录");
        }
        return value;
    }

    private static String historyMediaId(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少 TMDB ID，联动删除无法匹配整理记录");
        String value = id.strip();
        if (value.isEmpty() || value.length() > 128 || value.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("TMDB ID 无法登记为 MoviePilot 整理记录");
        }
        return value;
    }

    private static String historyYear(String year) {
        if (year == null || !year.strip().matches("\\d{4}")) return null;
        return year.strip();
    }

    private static URI endpoint(Config config, String action) {
        return api(config, "/api/v1/plugin/P115StrmHelper/" + action);
    }

    private static URI api(Config config, String path) {
        String host = config.getMoviePilotHost() == null ? "" : config.getMoviePilotHost().strip().replaceFirst("/+$", "");
        String key = config.getMoviePilotApiKey() == null ? "" : config.getMoviePilotApiKey().strip();
        if (key.isEmpty()) throw new IllegalArgumentException("请填写 MoviePilot API Key");
        try {
            URI uri = URI.create(host);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            return URI.create(host + path + "?apikey=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("请输入有效的 MoviePilot HTTP 或 HTTPS 地址");
        }
    }

    static void validate(Config config) {
        EpisodeImportProbe.strmRoot(config);
        cloudPath(config.getOpenListStrmCloudRoot());
        cloudPath(config.getMoviePilotPanRoot());
        storageName(config);
        endpoint(config, "api_strm_sync_creata");
    }

    public void test(Config config) {
        validate(config);
        var request = HttpRequest.newBuilder(endpoint(config, "get_status")).timeout(Duration.ofSeconds(20)).GET().build();
        JsonObject body = send(request);
        JsonObject data = body.getAsJsonObject("data");
        if (data == null || !data.has("enabled") || !data.get("enabled").getAsBoolean()
                || !data.has("has_client") || !data.get("has_client").getAsBoolean()) {
            throw new IllegalStateException("请启用 P115StrmHelper 插件并配置有效的 115 登录信息");
        }
    }

    public void generate(Config config, Plan plan) {
        var request = HttpRequest.newBuilder(endpoint(config, "api_strm_sync_creata"))
                .timeout(Duration.ofMinutes(timeoutMinutes(config))).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GsonStatic.toJson(Map.of("data", plan.files())))).build();
        JsonObject body = send(request);
        Integer code = integer(body.get("code"));
        if (code == null) throw new IllegalStateException("MoviePilot API 响应缺少有效的业务码");
        JsonObject data = object(body.get("data"));
        JsonElement failures = data.get("fail");
        var successCount = integer(data.get("success_count"));
        var failCount = integer(data.get("fail_count"));
        if (code == 10200 && Integer.valueOf(plan.files().size()).equals(successCount) && Integer.valueOf(0).equals(failCount)
                && (failures == null || failures.isJsonArray() && failures.getAsJsonArray().isEmpty())) return;

        JsonObject firstFailure = failures != null && failures.isJsonArray() && !failures.getAsJsonArray().isEmpty()
                ? object(failures.getAsJsonArray().get(0)) : new JsonObject();
        Integer fileCode = integer(firstFailure.get("code"));
        String reason = message(firstFailure.get("reason"), config);
        if (reason.isEmpty()) reason = message(body.get("msg"), config);
        String detail = "MoviePilot 业务码 " + code;
        if (fileCode != null) detail += "，文件错误码 " + fileCode;
        if (successCount != null && failCount != null) detail += "（成功 " + successCount + "，失败 " + failCount + "）";
        throw new IllegalStateException(reason.isEmpty() ? detail : detail + " · " + reason);
    }

    public void recordTransfer(Config config, TransferHistory history) {
        postHistory(config, history, "move");
    }

    private void postHistory(Config config, TransferHistory history, String mode) {
        var body = new LinkedHashMap<String, Object>();
        body.put("src_storage", history.storage());
        body.put("dest_storage", history.storage());
        body.put("src", history.source());
        body.put("dest", history.destination());
        body.put("mode", mode);
        body.put("type", history.type());
        body.put("title", history.title());
        if (history.year() != null) body.put("year", history.year());
        body.put("media_source", "themoviedb");
        body.put("media_id", history.mediaId());
        if (history.seasons() != null) body.put("seasons", history.seasons());
        if (history.episodes() != null) body.put("episodes", history.episodes());
        HttpRequest request = HttpRequest.newBuilder(api(config, "/api/v1/history/transfer"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GsonStatic.toJson(body))).build();
        HttpText response = exchange(request);
        if (response.status == 404) throw new UnsupportedHistory();
        if (response.status == 422 && "move".equals(mode) && response.body.contains("移动登记要求源文件已经不存在")) {
            postHistory(config, history, "copy");
            return;
        }
        if (response.status < 200 || response.status >= 300) {
            String detail = historyDetail(response.body, config);
            throw new IllegalStateException(detail.isEmpty()
                    ? "MoviePilot API 返回 HTTP " + response.status
                    : "MoviePilot API 返回 HTTP " + response.status + " · " + detail);
        }
        JsonObject payload;
        try {
            payload = GsonStatic.GSON.fromJson(response.body, JsonObject.class);
        } catch (com.google.gson.JsonParseException | IllegalArgumentException e) {
            throw new IllegalStateException("MoviePilot API 响应格式无效");
        }
        if (payload == null || !payload.has("success") || payload.get("success").isJsonNull()
                || !payload.get("success").getAsBoolean()) {
            String detail = historyDetail(response.body, config);
            throw new IllegalStateException(detail.isEmpty() ? "MoviePilot 未接受整理记录" : "MoviePilot 未接受整理记录 · " + detail);
        }
    }

    private static String historyDetail(String body, Config config) {
        try {
            JsonObject payload = GsonStatic.GSON.fromJson(body, JsonObject.class);
            if (payload == null) return "";
            JsonElement detail = payload.get("detail");
            if (detail == null) detail = payload.get("message");
            if (detail == null) detail = payload.get("msg");
            return message(detailElement(detail), config);
        } catch (com.google.gson.JsonParseException | IllegalArgumentException | IllegalStateException e) {
            return "";
        }
    }

    private static JsonElement detailElement(JsonElement detail) {
        if (detail == null || detail.isJsonNull() || detail.isJsonPrimitive()) return detail;
        if (!detail.isJsonArray() || detail.getAsJsonArray().isEmpty()) return null;
        JsonElement first = detail.getAsJsonArray().get(0);
        if (first.isJsonObject() && first.getAsJsonObject().has("msg")) return first.getAsJsonObject().get("msg");
        return first.isJsonPrimitive() ? first : null;
    }

    private static JsonObject object(JsonElement value) {
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : new JsonObject();
    }

    private static Integer integer(JsonElement value) {
        if (value == null || !value.isJsonPrimitive()) return null;
        try {
            return Integer.valueOf(value.getAsString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String message(JsonElement value, Config config) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return "";
        return ExceptionUtils.safeServiceMessage(value.getAsString(), config.getMoviePilotApiKey());
    }

    private record HttpText(int status, String body) {}

    private JsonObject send(HttpRequest request) {
        HttpText response = exchange(request);
        if (response.status < 200 || response.status >= 300) {
            throw new IllegalStateException("MoviePilot API 返回 HTTP " + response.status);
        }
        try {
            JsonObject body = GsonStatic.GSON.fromJson(response.body, JsonObject.class);
            if (body == null) throw new IllegalArgumentException();
            return body;
        } catch (com.google.gson.JsonParseException | IllegalArgumentException e) {
            throw new IllegalStateException("MoviePilot API 响应格式无效");
        }
    }

    private HttpText exchange(HttpRequest request) {
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new HttpText(response.statusCode(), response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("MoviePilot 请求已中断");
        } catch (HttpTimeoutException e) {
            throw new IllegalStateException("MoviePilot 连接或响应超时（" + e.getClass().getSimpleName() + "）");
        } catch (IOException e) {
            // Never expose a request URI: its query contains the MoviePilot API key.
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            String reason = cause instanceof UnresolvedAddressException || cause instanceof java.net.UnknownHostException
                    ? "无法解析 MoviePilot 地址" : "MoviePilot 网络请求失败";
            throw new IllegalStateException(reason + "（" + cause.getClass().getSimpleName() + "）");
        }
    }
}
