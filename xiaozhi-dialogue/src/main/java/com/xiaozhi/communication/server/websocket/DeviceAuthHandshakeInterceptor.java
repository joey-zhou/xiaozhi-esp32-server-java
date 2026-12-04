package com.xiaozhi.communication.server.websocket;

import com.xiaozhi.common.model.bo.DeviceBO;
import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.communication.WebChatDevice;
import com.xiaozhi.communication.auth.DeviceAuthService;
import com.xiaozhi.common.web.CurrentUser;
import jakarta.annotation.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;

/**
 * WS 握手鉴权：MAC 设备验 OTA 签发的 HMAC token，web 端验管理端登录态。
 * 设备身份只在此判定一次并写入 {@link #ATTR_DEVICE_ID}，建连后不再二次解析请求头或 query。
 */
@Slf4j
@Component
public class DeviceAuthHandshakeInterceptor implements HandshakeInterceptor {

    /** 握手属性键：本连接被判定的设备标识 */
    public static final String ATTR_DEVICE_ID = "deviceId";

    @Resource
    private DeviceAuthService deviceAuthService;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        Map<String, String> params = parseQuery(request.getURI().getRawQuery());
        String deviceId = firstNonBlank(request.getHeaders().getFirst("device-id"),
                params.get("device-id"));
        String token = stripBearer(request.getHeaders().getFirst("Authorization"));
        if (!StringUtils.hasText(token)) {
            token = stripBearer(firstNonBlank(params.get("token"), params.get("Authorization")));
        }

        // 网页聊天始终校验管理端登录态，不受设备鉴权开关影响
        if (WebChatDevice.isWebChat(deviceId)) {
            return verifyLogin(response, attributes, deviceId, token);
        }
        if (!deviceAuthService.isEnabled()) {
            return accept(attributes, deviceId);
        }

        if (!StringUtils.hasText(deviceId)) {
            return reject(response, "缺少device-id", null);
        }
        if (deviceAuthService.isAllowedDevice(deviceId)) {
            return accept(attributes, deviceId);
        }
        if (!StringUtils.hasText(token)) {
            return reject(response, "缺少token", deviceId);
        }
        if (DeviceBO.isMacAddress(deviceId)) {
            return deviceAuthService.verifyDeviceToken(token, deviceId)
                    ? accept(attributes, deviceId)
                    : reject(response, "设备token无效或已过期", deviceId);
        }
        return verifyLogin(response, attributes, deviceId, token);
    }

    /** 非 MAC 的会话身份必须与登录用户逐字一致 */
    private boolean verifyLogin(ServerHttpResponse response, Map<String, Object> attributes,
                                String deviceId, String token) {
        if (!StringUtils.hasText(token)) {
            return reject(response, "缺少token", deviceId);
        }
        try {
            Object loginId = StpUtil.getLoginIdByToken(token);
            if (loginId == null) {
                return reject(response, "登录token无效", deviceId);
            }
            if (!deviceId.equals(WebChatDevice.deviceIdOf(CurrentUser.parse(loginId)))) {
                return reject(response, "登录用户与会话身份不一致", deviceId);
            }
            return accept(attributes, deviceId);
        } catch (RuntimeException e) {
            log.debug("登录态校验异常 - DeviceId: {}", deviceId, e);
            return reject(response, "登录token无效", deviceId);
        }
    }

    /** 放行并把判定出的设备标识写进握手属性，供连接建立阶段取用 */
    private static boolean accept(Map<String, Object> attributes, String deviceId) {
        if (StringUtils.hasText(deviceId)) {
            attributes.put(ATTR_DEVICE_ID, deviceId);
        }
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    private boolean reject(ServerHttpResponse response, String reason, String deviceId) {
        log.warn("WS握手鉴权失败: {} - DeviceId: {}", reason, deviceId);
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        return false;
    }

    private static String stripBearer(String value) {
        return value != null && value.startsWith("Bearer ") ? value.substring(7) : value;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (StringUtils.hasText(v)) {
                return v;
            }
        }
        return null;
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new HashMap<>();
        if (!StringUtils.hasText(rawQuery)) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                params.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return params;
    }
}
