package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.config.DefaultConfigFactory;
import ani.rss.entity.Config;
import ani.rss.entity.OpenListFileInfo;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MoviePilotStrmClientTest {
    private static final String OK = "{\"code\":10200,\"data\":{\"success_count\":1,\"fail_count\":0,\"fail\":[]}}";
    private final AtomicReference<String> response = new AtomicReference<>(OK);
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<JsonObject> payload = new AtomicReference<>();
    private final AtomicReference<String> action = new AtomicReference<>();
    private final AtomicReference<String> key = new AtomicReference<>();
    private HttpServer server;
    private Config config;
    private final MoviePilotStrmClient client = new MoviePilotStrmClient();
    @TempDir Path directory;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/plugin/P115StrmHelper/", exchange -> {
            action.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            key.set(URLDecoder.decode(exchange.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
            if (exchange.getRequestMethod().equals("POST")) {
                assertEquals("application/json", exchange.getRequestHeaders().getFirst("Content-Type"));
                payload.set(GsonStatic.GSON.fromJson(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8), JsonObject.class));
            }
            byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.sendResponseHeaders(status.get(), body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        config = DefaultConfigFactory.create().setOpenListStrmRoot(directory.toString())
                .setMoviePilotHost("http://127.0.0.1:" + server.getAddress().getPort())
                .setMoviePilotApiKey("test-key+&?#");
    }

    @AfterEach
    void tearDown() { if (server != null) server.stop(0); }

    @Test
    void openListSaveTemplateUsesMediaRootAsPrefix() {
        config.setDownloadToolType("OpenList").setOpenListStrmCloudRoot("/115/Media/Animation/Link/");
        assertEquals("/115/Media/Animation/Link/${title}/Season ${season}",
                MoviePilotStrmClient.withMediaRoot(config, "/${title}/Season ${season}"));
        assertEquals("/115/Media/Animation/Link/${title}",
                MoviePilotStrmClient.withMediaRoot(config, "${title}"));
        assertEquals("/115/Media/Animation/Link/115/Media/Animation/Link/${title}/Season ${season}",
                MoviePilotStrmClient.withMediaRoot(config, "/115/Media/Animation/Link/${title}/Season ${season}"));
        assertEquals("/115/Media/Animation/Link/115/Media/Animation/Normal/${title}/Season ${season}",
                MoviePilotStrmClient.withMediaRoot(config, "/115/Media/Animation/Normal/${title}/Season ${season}"));
        config.setDownloadToolType("qBittorrent");
        assertEquals("/${title}/Season ${season}",
                MoviePilotStrmClient.withMediaRoot(config, "/${title}/Season ${season}"));
    }

    @Test
    void sendsActual115PathAndSharedAbsoluteOutputWithFlagsInsideFileItem() {
        var plan = MoviePilotStrmClient.plan(config, List.of(video("/115/Media/Animation/Link/番剧 A/Season 1", "番剧 A - S01E01.mkv")));
        client.generate(config, plan);
        assertEquals("POST /api/v1/plugin/P115StrmHelper/api_strm_sync_creata", action.get());
        assertEquals("apikey=test-key+&?#", key.get());
        assertEquals(1, payload.get().getAsJsonArray("data").size());
        var file = payload.get().getAsJsonArray("data").get(0).getAsJsonObject();
        assertEquals("/Media/Animation/Link/番剧 A/Season 1/番剧 A - S01E01.mkv", file.get("pan_path").getAsString());
        assertEquals(directory.toString(), file.get("local_path").getAsString());
        assertEquals("/Media/Animation/Link", file.get("pan_media_path").getAsString());
        assertTrue(file.get("scrape_metadata").getAsBoolean());
        assertTrue(file.get("media_server_refresh").getAsBoolean());
        assertFalse(payload.get().has("scrape_metadata"), "The file API uses per-item flags");
        assertEquals(List.of("番剧 A/Season 1/番剧 A - S01E01.strm"), plan.strms());
    }

    @Test
    void partialSuccessAndInvalidBusinessResponseAreNotTreatedAsComplete() {
        var plan = plan();
        response.set("""
                {"code":10200,"data":{"success_count":0,"fail_count":1,
                "fail":[{"code":10602,"reason":"115 文件不存在。https://example.test/path?apikey=another-secret， test-key+&?#"}]}}
                """);
        var failure = assertThrows(IllegalStateException.class, () -> client.generate(config, plan));
        assertTrue(failure.getMessage().contains("10200"));
        assertTrue(failure.getMessage().contains("10602"));
        assertTrue(failure.getMessage().contains("115 文件不存在"));
        assertFalse(failure.getMessage().contains(config.getMoviePilotApiKey()));
        assertFalse(failure.getMessage().contains("another-secret"));
        response.set("{\"code\":10400,\"data\":{\"success_count\":0,\"fail_count\":0}}");
        assertThrows(IllegalStateException.class, () -> client.generate(config, plan));
        response.set("{\"code\":10200,\"data\":{\"success_count\":0,\"fail_count\":0}}");
        assertThrows(IllegalStateException.class, () -> client.generate(config, plan));
    }

    @Test
    void connectionTestUsesReadOnlyPluginStatusAndRequiresInitializedClient() {
        response.set("{\"code\":0,\"data\":{\"enabled\":true,\"has_client\":true,\"running\":false}}");
        client.test(config);
        assertEquals("GET /api/v1/plugin/P115StrmHelper/get_status", action.get());
        assertNull(payload.get());
        response.set("{\"code\":0,\"data\":{\"enabled\":true,\"has_client\":false}}");
        assertThrows(IllegalStateException.class, () -> client.test(config));
    }

    @Test
    void httpAndMalformedResponseErrorsDoNotExposeApiKey() {
        status.set(401);
        var failure = assertThrows(IllegalStateException.class, () -> client.generate(config, plan()));
        assertTrue(failure.getMessage().contains("401"));
        assertFalse(failure.getMessage().contains(config.getMoviePilotApiKey()));
        assertNull(failure.getCause());
        status.set(200);
        response.set("<html>not the MoviePilot backend</html>");
        assertThrows(IllegalStateException.class, () -> client.generate(config, plan()));
    }

    @Test
    void cloudRootMappingUsesDirectoryBoundaryAndRejectsTraversal() {
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.plan(config,
                List.of(video("/115/Media/Animation/Link-other/番剧/Season 1", "video.mkv"))));
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.plan(config,
                List.of(video("/115/Media/Animation/Link/../其他目录", "video.mkv"))));
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.strmPath(config, "../outside.strm"));
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.strmPath(config, "/outside.strm"));
    }

    @Test
    void onlyOneVerifiedEpisodeVideoMayBeGeneratedAndSubtitlesAreNotStrms() {
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.plan(config,
                List.of(video("/115/Media/Animation/Link/番剧/Season 1", "video.ass"))));
        assertThrows(IllegalArgumentException.class, () -> MoviePilotStrmClient.plan(config,
                List.of(video("/115/Media/Animation/Link/番剧/Season 1", "video.mkv"),
                        video("/115/Media/Animation/Link/番剧/Season 1", "second.mkv"))));
    }

    @Test
    void connectionTestRejectsMissingDirectoryOrCredentialsAndEmbeddedUrlCredentials() {
        config.setMoviePilotApiKey("");
        assertThrows(IllegalArgumentException.class, () -> client.test(config));
        config.setMoviePilotApiKey("key").setMoviePilotHost("http://user:secret@127.0.0.1");
        var failure = assertThrows(IllegalArgumentException.class, () -> client.test(config));
        assertFalse(failure.getMessage().contains("secret"));
        config.setOpenListStrmRoot(directory.resolve("missing").toString());
        assertThrows(IllegalArgumentException.class, () -> client.test(config));
    }

    private MoviePilotStrmClient.Plan plan() {
        return MoviePilotStrmClient.plan(config,
                List.of(video("/115/Media/Animation/Link/番剧/Season 1", "番剧 - S01E01.mkv")));
    }

    private static OpenListFileInfo video(String path, String name) {
        return new OpenListFileInfo().setPath(path).setName(name).setIsDir(false).setSize(1024L);
    }
}
