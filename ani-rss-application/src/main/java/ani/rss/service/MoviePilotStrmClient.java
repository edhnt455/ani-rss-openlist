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

    private static URI endpoint(Config config, String action) {
        String host = config.getMoviePilotHost() == null ? "" : config.getMoviePilotHost().strip().replaceFirst("/+$", "");
        String key = config.getMoviePilotApiKey() == null ? "" : config.getMoviePilotApiKey().strip();
        if (key.isEmpty()) throw new IllegalArgumentException("请填写 MoviePilot API Key");
        try {
            URI uri = URI.create(host);
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException();
            }
            return URI.create(host + "/api/v1/plugin/P115StrmHelper/" + action
                    + "?apikey=" + URLEncoder.encode(key, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("请输入有效的 MoviePilot HTTP 或 HTTPS 地址");
        }
    }

    static void validate(Config config) {
        EpisodeImportProbe.strmRoot(config);
        cloudPath(config.getOpenListStrmCloudRoot());
        cloudPath(config.getMoviePilotPanRoot());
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

    private JsonObject send(HttpRequest request) {
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("MoviePilot API 返回 HTTP " + response.statusCode());
            }
            JsonObject body = GsonStatic.GSON.fromJson(response.body(), JsonObject.class);
            if (body == null) throw new IllegalArgumentException();
            return body;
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
        } catch (com.google.gson.JsonParseException | IllegalArgumentException e) {
            throw new IllegalStateException("MoviePilot API 响应格式无效");
        }
    }
}
