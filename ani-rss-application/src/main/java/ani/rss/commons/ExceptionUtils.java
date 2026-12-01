package ani.rss.commons;

import cn.hutool.core.util.StrUtil;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class ExceptionUtils {
    public static final Map<String, String> messageMap = Map.of(
            "SocketTimeoutException", "网络连接超时",
            "UnknownHostException", "DNS 解析出错",
            "SSLHandshakeException", "SSL握手异常"
    );

    public static String getMessage(Exception e) {
        String message = e.getMessage();
        if (StrUtil.isBlank(message)) {
            return "";
        }
        for (Map.Entry<String, String> item : messageMap.entrySet()) {
            String key = item.getKey();
            String value = item.getValue();
            if (message.startsWith(key + ":")) {
                message = value;
            }
        }
        return message;
    }

    public static String safeServiceMessage(String message, String... secrets) {
        if (message == null) return "";
        for (String secret : secrets) {
            if (StrUtil.isBlank(secret)) continue;
            message = message.replace(secret.strip(), "[已隐藏]")
                    .replace(URLEncoder.encode(secret.strip(), StandardCharsets.UTF_8), "[已隐藏]");
        }
        message = message.replaceAll("(?i)https?://[^\\s<>\"']+", "[URL]")
                .replaceAll("(?i)\\b(api[_-]?key|access[_-]?token|token|authorization|cookie|password)\\b[\"']?\\s*[:=]\\s*(?:\"[^\"]*\"|'[^']*'|(?:Bearer\\s+)?[^\\s,;]+)", "$1=[已隐藏]")
                .replaceAll("\\p{Cntrl}+", " ").strip();
        return StrUtil.maxLength(message, 320);
    }
}
