package ani.rss.service;

import ani.rss.commons.GsonStatic;
import ani.rss.commons.MavenUtils;
import ani.rss.entity.EmbyViews;
import ani.rss.entity.NotificationConfig;
import ani.rss.util.basic.HttpReq;
import ani.rss.util.other.ConfigUtil;
import cn.hutool.core.lang.Assert;
import cn.hutool.core.util.StrUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Slf4j
@Service
public class EmbyRefreshService {
    /**
     * 扫描媒体库
     */
    public void refresh(NotificationConfig notificationConfig) {
        refresh(notificationConfig, null);
    }

    public void refresh(NotificationConfig notificationConfig, String apiKey) {
        String embyApiKey = apiKey == null ? ConfigUtil.CONFIG.getEmbyImportApiKey() : apiKey;
        List<String> viewIds = notificationConfig.getEmbyRefreshViewIds();
        List<EmbyViews> views = getViews(notificationConfig, embyApiKey);

        Boolean isJellyfin = isJellyfin(notificationConfig, embyApiKey);

        List<String> newViewIds = views
                .stream()
                .filter(view -> viewIds.contains(view.getId()))
                .peek(view -> refresh(view, notificationConfig, embyApiKey, isJellyfin))
                .map(EmbyViews::getId)
                .toList();

        notificationConfig.setEmbyRefreshViewIds(newViewIds);
    }

    /**
     * 扫描指定媒体库，根据服务类型选择刷新接口。
     *
     * @param embyViews          媒体库
     * @param notificationConfig 包含媒体服务器地址和 API 密钥的通知配置
     */
    public void refresh(EmbyViews embyViews, NotificationConfig notificationConfig) {
        String key = ConfigUtil.CONFIG.getEmbyImportApiKey();
        refresh(embyViews, notificationConfig, key, isJellyfin(notificationConfig, key));
    }

    private void refresh(EmbyViews embyViews, NotificationConfig notificationConfig, String embyApiKey, boolean isJellyfin) {
        String embyHost = notificationConfig.getEmbyHost();

        Assert.notBlank(embyHost, "embyHost 为空");

        String id = embyViews.getId();
        String s = "Recursive=true&ImageRefreshMode=Default&MetadataRefreshMode=Default&ReplaceAllImages=false&ReplaceAllMetadata=false";

        // Emby 的刷新接口带 /emby 前缀，Jellyfin 使用 /Items 路径。
        String url = embyHost + "/emby/Items/" + id + "/Refresh?" + s;
        if (isJellyfin) {
            url = embyHost + "/Items/" + id + "/Refresh?" + s;
        }

        HttpReq.post(url)
                .headerMap(toHeaderMap(embyApiKey), true)
                .then(res -> {
                    if (res.isOk()) {
                        log.info("正在扫描 Emby 媒体库 id: {} name: {}", embyViews.getId(), embyViews.getName());
                    } else {
                        int status = res.getStatus();
                        log.error("扫描 Emby 媒体库出错 id: {} name: {} status: {}", embyViews.getId(), embyViews.getName(), status);
                    }
                });
    }

    /**
     * 获取媒体库列表
     *
     * @param notificationConfig 包含媒体服务器地址和 API 密钥的通知配置
     * @return 媒体库列表
     */
    public List<EmbyViews> getViews(NotificationConfig notificationConfig) {
        return getViews(notificationConfig, null);
    }

    public List<EmbyViews> getViews(NotificationConfig notificationConfig, String apiKey) {
        String embyHost = notificationConfig.getEmbyHost();
        String embyApiKey = apiKey == null ? ConfigUtil.CONFIG.getEmbyImportApiKey() : apiKey;

        Assert.notBlank(embyHost, "embyHost 为空");

        JsonArray items = HttpReq.get(embyHost + "/Library/MediaFolders")
                .headerMap(toHeaderMap(embyApiKey), true)
                .thenFunction(res -> {
                    HttpReq.assertStatus(res);
                    JsonObject body = GsonStatic.fromJson(res.body(), JsonObject.class);
                    return body.get("Items").getAsJsonArray();
                });
        return GsonStatic.fromJsonList(items, EmbyViews.class);
    }

    /**
     * 查询公开的系统信息，根据产品名称判断服务端是否为 Jellyfin。
     *
     * @param notificationConfig 包含媒体服务器地址和 API 密钥的通知配置
     * @return 产品名称为 Jellyfin Server 时返回 true，其余情况返回 false
     */
    private Boolean isJellyfin(NotificationConfig notificationConfig, String embyApiKey) {
        String embyHost = notificationConfig.getEmbyHost();
        Assert.notBlank(embyHost, "embyHost 为空");

        JsonObject jsonObject = HttpReq.get(embyHost + "/System/Info/Public")
                .headerMap(toHeaderMap(embyApiKey), true)
                .thenFunction(res -> {
                    HttpReq.assertStatus(res);
                    return GsonStatic.fromJson(res.body(), JsonObject.class);
                });

        JsonElement productName = jsonObject.get("ProductName");
        // 产品名称缺失或为 JSON null 时，扫描请求沿用 Emby 的刷新路径。
        if (Objects.isNull(productName) || productName.isJsonNull()) {
            return false;
        }

        return "Jellyfin Server".equals(productName.getAsString());
    }

    /**
     * 为查询服务信息、获取媒体库列表和扫描媒体库构造 MediaBrowser 认证头。
     *
     * @param embyApiKey 媒体服务器 API 密钥
     * @return 包含令牌、客户端名称和当前应用版本的 Authorization 请求头映射
     */
    private Map<String, String> toHeaderMap(String embyApiKey) {
        Assert.notBlank(embyApiKey, "embyApiKey 为空");

        String s = """
                MediaBrowser Token="{}", Client="ani-rss", Version="{}"
                """;

        String version = MavenUtils.getVersion();

        // 去掉文本块末尾的换行，再将 API 密钥和应用版本填入请求头。
        s = StrUtil.format(s.trim(), embyApiKey, version);

        return Map.of("Authorization", s);
    }
}
