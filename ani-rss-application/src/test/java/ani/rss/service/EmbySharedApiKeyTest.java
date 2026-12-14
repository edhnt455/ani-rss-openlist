package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.config.DefaultConfigFactory;
import ani.rss.controller.EmbyController;
import ani.rss.entity.Config;
import ani.rss.entity.NotificationConfig;
import ani.rss.enums.NotificationStatusEnum;
import ani.rss.enums.NotificationTypeEnum;
import ani.rss.notification.EmbyRefreshNotification;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.basic.LogUtil;
import ani.rss.util.other.ConfigUtil;
import ani.rss.util.other.TorrentUtil;
import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.ObjectUtil;
import cn.hutool.extra.spring.SpringUtil;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EmbySharedApiKeyTest {
    @TempDir Path directory;
    private Config original;
    private String previousConfigDirectory;
    private final List<String> tokens = new ArrayList<>();
    private final EmbyRefreshService refresh = new EmbyRefreshService();

    @BeforeEach
    void setUp() {
        original = ObjectUtil.clone(ConfigUtil.CONFIG);
        previousConfigDirectory = System.getProperty("CONFIG");
        System.setProperty("CONFIG", directory.toString());
        BeanUtil.copyProperties(DefaultConfigFactory.create(), ConfigUtil.CONFIG);
    }

    @AfterEach
    void tearDown() {
        BeanUtil.copyProperties(original, ConfigUtil.CONFIG);
        if (previousConfigDirectory == null) System.clearProperty("CONFIG");
        else System.setProperty("CONFIG", previousConfigDirectory);
    }

    @Test
    void legacyNotificationKeyMigratesOnLoadAndIsSavedOnlyOnce() throws IOException {
        Path file = directory.resolve(ConfigUtil.FILE_NAME);
        Files.writeString(file, """
                {"notificationConfigList":[
                  {"notificationType":"EMBY_REFRESH","embyApiKey":" legacy-token "}
                ]}
                """);
        try (var downloads = mockStatic(TorrentUtil.class); var logs = mockStatic(LogUtil.class)) {
            ConfigUtil.load();
            assertEquals("legacy-token", ConfigUtil.CONFIG.getEmbyImportApiKey());
            assertNull(ConfigUtil.CONFIG.getNotificationConfigList().getFirst().getEmbyApiKey());
            ConfigUtil.sync();
            var saved = GsonStatic.GSON.fromJson(Files.readString(file), com.google.gson.JsonObject.class);
            assertEquals("legacy-token", saved.get("embyImportApiKey").getAsString());
            assertFalse(saved.getAsJsonArray("notificationConfigList").get(0).getAsJsonObject().has("embyApiKey"));
            ConfigUtil.CONFIG.setEmbyImportApiKey("");
            ConfigUtil.load();
            assertEquals("legacy-token", ConfigUtil.CONFIG.getEmbyImportApiKey());
        }
    }

    @Test
    void existingImportKeyWinsWithoutChangingOtherNotificationSettings() {
        var mail = NotificationConfig.createNotificationConfig().setNotificationType(NotificationTypeEnum.MAIL);
        var channel = channel().setEmbyApiKey("old-refresh-token");
        String originalMail = GsonStatic.toJson(mail);
        Config config = DefaultConfigFactory.create().setEmbyImportApiKey(" import-token ")
                .setNotificationConfigList(List.of(mail, channel));
        ConfigUtil.format(config);
        assertEquals("import-token", config.getEmbyImportApiKey());
        assertNull(channel.getEmbyApiKey());
        assertEquals(originalMail, GsonStatic.toJson(mail));
    }

    @Test
    void migrationSkipsEmptyKeysAndUnrelatedChannels() {
        var mail = NotificationConfig.createNotificationConfig().setNotificationType(NotificationTypeEnum.MAIL)
                .setEmbyApiKey("unrelated-token");
        Config config = DefaultConfigFactory.create().setEmbyImportApiKey(null)
                .setNotificationConfigList(List.of(mail, channel().setEmbyApiKey(" "),
                        channel().setEmbyApiKey("first-token"), channel().setEmbyApiKey("second-token")));
        ConfigUtil.format(config);
        assertEquals("first-token", config.getEmbyImportApiKey());
        assertTrue(config.getNotificationConfigList().stream()
                .filter(it -> it.getNotificationType() == NotificationTypeEnum.EMBY_REFRESH)
                .allMatch(it -> it.getEmbyApiKey() == null));
    }

    @Test
    void editingOrClearingSharedKeyCannotRestoreLegacyKey() {
        var channel = channel().setEmbyApiKey("legacy-token");
        Config config = DefaultConfigFactory.create().setNotificationConfigList(List.of(channel));
        ConfigUtil.format(config);
        config.setEmbyImportApiKey("replacement-token");
        ConfigUtil.format(config);
        assertEquals("replacement-token", config.getEmbyImportApiKey());
        config.setEmbyImportApiKey("");
        ConfigUtil.format(config);
        Config loaded = GsonStatic.fromJson(GsonStatic.toJson(config), Config.class);
        ConfigUtil.format(loaded);
        assertEquals("", loaded.getEmbyImportApiKey());
        assertNull(loaded.getNotificationConfigList().getFirst().getEmbyApiKey());
    }

    @Test
    void importChecksAndRefreshRequestsUseSharedKeyAndFollowRotation() {
        String host = "http://emby:8096";
        ConfigUtil.CONFIG.setEmbyImportHost(host).setEmbyImportApiKey("shared-token");
        var channel = channel().setEmbyHost(host).setEmbyApiKey("stale-channel-token");
        try (var http = mockEmby()) {
            assertEquals(1, EpisodeImportProbe.libraries(ConfigUtil.CONFIG).size());
            assertEquals(1, refresh.getViews(channel).size());
            refresh.refresh(channel);
            assertEquals(List.of("shared-token", "shared-token", "shared-token", "shared-token", "shared-token"), tokens);
            tokens.clear();
            ConfigUtil.CONFIG.setEmbyImportApiKey("rotated-token");
            EpisodeImportProbe.libraries(ConfigUtil.CONFIG);
            refresh.refresh(channel);
            assertEquals(List.of("rotated-token", "rotated-token", "rotated-token", "rotated-token"), tokens);
            http.verify(() -> HttpReq.post(startsWith(host + "/emby/Items/anime/Refresh?")), times(2));
        }
    }

    @Test
    void mediaLibraryAndNotificationTestsUseUnsavedSharedKey() {
        String host = "http://emby:8096";
        ConfigUtil.CONFIG.setEmbyImportApiKey("saved-token");
        Config draft = new Config().setEmbyImportHost(host).setEmbyImportApiKey("draft-token");
        var channel = channel().setEmbyHost(host).setEmbyApiKey(draft.getEmbyImportApiKey());
        try (var http = mockEmby(); var spring = mockStatic(SpringUtil.class)) {
            EpisodeImportProbe.libraries(draft);
            var controller = new EmbyController();
            ReflectionTestUtils.setField(controller, "embyRefreshService", refresh);
            controller.getEmbyViews(channel);
            spring.when(() -> SpringUtil.getBean(EmbyRefreshService.class)).thenReturn(refresh);
            new EmbyRefreshNotification().test(channel, null, "test", NotificationStatusEnum.DOWNLOAD_START);
        }
        assertEquals(List.of("draft-token", "draft-token", "draft-token", "draft-token", "draft-token"), tokens);
        assertEquals("saved-token", ConfigUtil.CONFIG.getEmbyImportApiKey());
    }

    @Test
    void emptySharedOrDraftKeyFailsWithoutUsingOldChannelKey() {
        var channel = channel().setEmbyHost("http://localhost:8096").setEmbyApiKey("stale-channel-token");
        ConfigUtil.CONFIG.setEmbyImportApiKey("");
        assertThrows(IllegalArgumentException.class, () -> refresh.getViews(channel));
        assertThrows(IllegalArgumentException.class, () -> refresh.refresh(channel));
        ConfigUtil.CONFIG.setEmbyImportApiKey("saved-token");
        assertThrows(IllegalArgumentException.class, () -> refresh.getViews(channel, ""));
        assertThrows(IllegalArgumentException.class, () -> refresh.refresh(channel, ""));
    }

    private NotificationConfig channel() {
        return NotificationConfig.createNotificationConfig().setNotificationType(NotificationTypeEnum.EMBY_REFRESH)
                .setEmbyRefreshViewIds(List.of("anime"));
    }

    @Test
    void jellyfinRefreshUsesItemsWithoutEmbyPrefix() {
        String host = "http://jellyfin:8096";
        try (var http = mockEmby("Jellyfin Server")) {
            refresh.refresh(channel().setEmbyHost(host), "draft-token");
            http.verify(() -> HttpReq.post(startsWith(host + "/Items/anime/Refresh?")));
            assertEquals(List.of("draft-token", "draft-token", "draft-token"), tokens);
        }
    }

    private MockedStatic<HttpReq> mockEmby() {
        return mockEmby("Emby Server");
    }

    private MockedStatic<HttpReq> mockEmby(String product) {
        var request = mock(HttpRequest.class, RETURNS_SELF);
        var response = mock(HttpResponse.class);
        when(response.body()).thenReturn("{\"ProductName\":\"" + product + "\",\"Items\":[{\"Id\":\"anime\",\"Name\":\"动漫\"}]}");
        when(response.isOk()).thenReturn(true);
        when(request.header(eq("X-Emby-Token"), anyString())).thenAnswer(call -> {
            tokens.add(call.getArgument(1));
            return request;
        });
        when(request.headerMap(anyMap(), eq(true))).thenAnswer(call -> {
            String auth = call.<java.util.Map<String, String>>getArgument(0).get("Authorization");
            assertTrue(auth.startsWith("MediaBrowser Token=\""));
            tokens.add(auth.split("\"")[1]);
            return request;
        });
        when(request.thenFunction(any())).thenAnswer(call ->
                call.<Function<HttpResponse, ?>>getArgument(0).apply(response));
        var http = mockStatic(HttpReq.class);
        http.when(() -> HttpReq.get(anyString())).thenReturn(request);
        http.when(() -> HttpReq.post(anyString())).thenReturn(request);
        return http;
    }
}
