package com.xiaozhi.user.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaozhi.utils.JsonUtil;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.user.service.WxLoginService;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * 微信登录服务实现
 */
@Service
public class WxLoginServiceImpl implements WxLoginService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    /** 扫码登录的 state：发出授权地址时记下，回调核对后删掉 */
    private static final String WEB_STATE_KEY_PREFIX = "xiaozhi:wx-web-login:state:";
    /** 从打开二维码到扫完确认，留足十分钟 */
    private static final Duration WEB_STATE_TTL = Duration.ofMinutes(10);

    @Value("${wechat.appid:}")
    private String appid;

    @Value("${wechat.secret:}")
    private String secret;

    /** 开放平台网站应用，与小程序是两套 AppID */
    @Value("${wechat.web.appid:}")
    private String webAppid;

    @Value("${wechat.web.secret:}")
    private String webSecret;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    private final SecureRandom random = new SecureRandom();

    private final RestTemplate restTemplate = newRestTemplate();
    private final ObjectMapper objectMapper = JsonUtil.copy();
    
    /** 建带超时的 RestTemplate；默认的 SimpleClientHttpRequestFactory 不设超时即为无限等待。 */
    private static RestTemplate newRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT);
        factory.setReadTimeout(READ_TIMEOUT);
        return new RestTemplate(factory);
    }

    @Override
    public Map<String, String> getWxLoginInfo(String code) {
        // 微信小程序登录API地址
        String url = "https://api.weixin.qq.com/sns/jscode2session";
        
        // 构建完整URL，包含查询参数
        String fullUrl = String.format("%s?appid=%s&secret=%s&js_code=%s&grant_type=authorization_code",
                url, appid, secret, code);
        
        // 发送请求
        String response = restTemplate.getForObject(fullUrl, String.class);
        
        // 解析响应
        Map<String, String> result = new HashMap<>();
        try {
            // 使用Jackson解析JSON
            Map<String, Object> responseMap = objectMapper.readValue(response, Map.class);
            if (responseMap.containsKey("openid")) {
                result.put("openid", (String) responseMap.get("openid"));
                result.put("session_key", (String) responseMap.get("session_key"));
                
                // 如果有unionid，也保存下来
                if (responseMap.containsKey("unionid")) {
                    result.put("unionid", (String) responseMap.get("unionid"));
                }
            }
        } catch (Exception e) {
            throw new OperationFailedException("解析微信登录响应失败", e);
        }
        
        return result;
    }

    @Override
    public String webAuthorizeUrl(String redirectUri) {
        requireWebApp();
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String state = HexFormat.of().formatHex(bytes);
        stringRedisTemplate.opsForValue().set(WEB_STATE_KEY_PREFIX + state, "1", WEB_STATE_TTL);
        return "https://open.weixin.qq.com/connect/qrconnect?appid=" + webAppid
                + "&redirect_uri=" + URLEncoder.encode(redirectUri, StandardCharsets.UTF_8)
                + "&response_type=code&scope=snsapi_login&state=" + state + "#wechat_redirect";
    }

    @Override
    public WechatIdentity exchangeWebCode(String code, String state) {
        requireWebApp();
        if (!StringUtils.hasText(state)
                || stringRedisTemplate.opsForValue().getAndDelete(WEB_STATE_KEY_PREFIX + state) == null) {
            throw new IllegalArgumentException("扫码已过期，请重新扫码");
        }
        String url = String.format(
                "https://api.weixin.qq.com/sns/oauth2/access_token?appid=%s&secret=%s&code=%s&grant_type=authorization_code",
                webAppid, webSecret, URLEncoder.encode(code, StandardCharsets.UTF_8));
        Map<String, Object> response;
        try {
            response = objectMapper.readValue(restTemplate.getForObject(url, String.class), Map.class);
        } catch (Exception e) {
            throw new OperationFailedException("解析微信扫码登录响应失败", e);
        }
        Object openId = response.get("openid");
        if (openId == null) {
            throw new IllegalArgumentException("微信扫码登录失败（错误码 " + response.get("errcode") + "），请重新扫码");
        }
        Object unionId = response.get("unionid");
        return new WechatIdentity(openId.toString(), unionId != null ? unionId.toString() : null);
    }

    private void requireWebApp() {
        if (!StringUtils.hasText(webAppid) || !StringUtils.hasText(webSecret)) {
            throw new IllegalStateException("还没有配置微信扫码登录");
        }
    }
}
