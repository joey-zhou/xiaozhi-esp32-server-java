package com.xiaozhi.ai.utils;

import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.Locale;

/**
 * 阿里云百炼（DashScope）的 WebSocket 接入地址，取自配置的 apiUrl，留空用国内默认地址。
 * 国际站账号要连 dashscope-intl，百炼业务空间要连 &lt;空间ID&gt;.&lt;地域&gt;.maas.aliyuncs.com。
 * 只认阿里这三类域名、只取主机名，免得配置面板被用来把 API Key 发到别处
 */
public final class DashScopeEndpoints {

    private static final String DEFAULT_HOST = "dashscope.aliyuncs.com";

    private DashScopeEndpoints() {
    }

    /** CosyVoice、Sambert 等合成与识别用的推理地址 */
    public static String inference(String apiUrl) {
        return "wss://" + host(apiUrl) + "/api-ws/v1/inference/";
    }

    /** Qwen 实时合成与识别用的地址 */
    public static String realtime(String apiUrl) {
        return "wss://" + host(apiUrl) + "/api-ws/v1/realtime";
    }

    /**
     * @throws IllegalArgumentException 不是 wss、带了账密/查询串/非 443 端口，或不是阿里的域名
     */
    static String host(String apiUrl) {
        if (!StringUtils.hasText(apiUrl)) {
            return DEFAULT_HOST;
        }
        URI uri;
        try {
            uri = URI.create(apiUrl.trim());
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
        String host = uri.getHost() == null ? null : uri.getHost().toLowerCase(Locale.ROOT);
        if (!"wss".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443) || !allowedHost(host)) {
            throw invalid();
        }
        return host;
    }

    private static boolean allowedHost(String host) {
        return host.equals(DEFAULT_HOST) || host.equals("dashscope-intl.aliyuncs.com") || host.endsWith(".maas.aliyuncs.com");
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("阿里云 API 地址只能是 wss://dashscope.aliyuncs.com、"
                + "wss://dashscope-intl.aliyuncs.com 或 wss://<空间ID>.<地域>.maas.aliyuncs.com");
    }
}
