package ani.rss.controller;

import ani.rss.annotation.Auth;
import ani.rss.commons.GsonStatic;
import ani.rss.entity.Ani;
import ani.rss.entity.Config;
import ani.rss.entity.EmbyViews;
import ani.rss.entity.web.Result;
import ani.rss.service.EpisodeImportService;
import ani.rss.util.other.AniUtil;
import ani.rss.util.other.ConfigUtil;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Objects;

@RestController
public class EpisodeImportController {
    private final EpisodeImportService service;

    public EpisodeImportController(EpisodeImportService service) {
        this.service = service;
    }

    public record Request(String id, Double episode) {}

    @Auth
    @PostMapping("/openList/episodes")
    public Result<EpisodeImportService.View> episodes(@RequestBody Request request) {
        return Result.success(service.view(subscription(request.id())));
    }

    @Auth
    @PostMapping("/openList/episodes/check")
    public Result<Void> check(@RequestBody Request request) {
        service.check(subscription(request.id()), request.episode());
        return Result.success();
    }

    @Auth
    @PostMapping("/openList/import/test")
    public Result<List<EmbyViews>> test(@RequestBody Config config) {
        return Result.success(service.test(config));
    }

    @PostMapping("/openList/import/webhook")
    public ResponseEntity<Void> webhook(@RequestParam(defaultValue = "") String token, HttpServletRequest request)
            throws IOException {
        String secret = ConfigUtil.CONFIG.getEmbyImportWebhookToken();
        if (secret.isBlank() || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8))) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        String contentType = request.getContentType();
        String payload = contentType != null && contentType.startsWith("multipart/")
                ? request.getParameter("data") : new String(request.getInputStream().readNBytes(1_048_577),
                StandardCharsets.UTF_8);
        if (payload == null || payload.length() > 1_048_576) return ResponseEntity.badRequest().build();
        JsonObject event;
        try {
            event = GsonStatic.GSON.fromJson(payload, JsonObject.class);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if (event != null && event.has("Event") && event.get("Event").isJsonPrimitive()
                && "library.new".equalsIgnoreCase(event.get("Event").getAsString())) {
            service.poll();
        }
        return ResponseEntity.noContent().build();
    }

    private Ani subscription(String id) {
        return AniUtil.ANI_LIST.stream().filter(ani -> Objects.equals(ani.getId(), id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("订阅不存在"));
    }
}
