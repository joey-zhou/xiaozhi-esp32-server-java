package com.xiaozhi.user.service.impl;

import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.user.service.WxLoginService.WechatIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class WxLoginServiceImplTest {

    @Test
    void getWxLoginInfoParsesOpenIdSessionKeyAndUnionId() {
        WxLoginServiceImpl wxLoginService = new WxLoginServiceImpl();
        ReflectionTestUtils.setField(wxLoginService, "appid", "app-1");
        ReflectionTestUtils.setField(wxLoginService, "secret", "secret-1");
        RestTemplate restTemplate = (RestTemplate) ReflectionTestUtils.getField(wxLoginService, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();

        String url = "https://api.weixin.qq.com/sns/jscode2session?appid=app-1&secret=secret-1&js_code=code-1&grant_type=authorization_code";
        server.expect(requestTo(url))
            .andRespond(withSuccess("""
                {"openid":"openid-1","session_key":"session-1","unionid":"union-1"}
                """, MediaType.APPLICATION_JSON));

        Map<String, String> result = wxLoginService.getWxLoginInfo("code-1");

        assertThat(result).containsEntry("openid", "openid-1");
        assertThat(result).containsEntry("session_key", "session-1");
        assertThat(result).containsEntry("unionid", "union-1");
        server.verify();
    }

    @Test
    void getWxLoginInfoThrowsWhenResponseCannotBeParsed() {
        WxLoginServiceImpl wxLoginService = new WxLoginServiceImpl();
        ReflectionTestUtils.setField(wxLoginService, "appid", "app-1");
        ReflectionTestUtils.setField(wxLoginService, "secret", "secret-1");
        RestTemplate restTemplate = (RestTemplate) ReflectionTestUtils.getField(wxLoginService, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();

        String url = "https://api.weixin.qq.com/sns/jscode2session?appid=app-1&secret=secret-1&js_code=code-1&grant_type=authorization_code";
        server.expect(requestTo(url))
            .andRespond(withSuccess("not-json", MediaType.TEXT_PLAIN));

        assertThatThrownBy(() -> wxLoginService.getWxLoginInfo("code-1"))
            .isInstanceOf(OperationFailedException.class)
            .hasMessage("解析微信登录响应失败");

        server.verify();
    }

    @Test
    void theQrPageAddressCarriesAOneShotState() {
        WxLoginServiceImpl wxLoginService = webConfigured();
        ValueOperations<String, String> states = states(wxLoginService);

        String url = wxLoginService.webAuthorizeUrl("https://xz.example.com/login/wechat?redirect=/devices");

        assertThat(url).startsWith("https://open.weixin.qq.com/connect/qrconnect?appid=web-app")
            .contains("redirect_uri=https%3A%2F%2Fxz.example.com%2Flogin%2Fwechat%3Fredirect%3D%2Fdevices")
            .contains("scope=snsapi_login")
            .endsWith("#wechat_redirect");
        String state = url.replaceAll(".*state=([0-9a-f]+)#.*", "$1");
        assertThat(state).hasSize(32);
        verify(states).set("xiaozhi:wx-web-login:state:" + state, "1", Duration.ofMinutes(10));
    }

    @Test
    void aStateThatWasNeverIssuedIsRejectedBeforeCallingWechat() {
        WxLoginServiceImpl wxLoginService = webConfigured();
        when(states(wxLoginService).getAndDelete("xiaozhi:wx-web-login:state:forged")).thenReturn(null);
        RestTemplate restTemplate = (RestTemplate) ReflectionTestUtils.getField(wxLoginService, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.bindTo(restTemplate).build();

        assertThatThrownBy(() -> wxLoginService.exchangeWebCode("code-1", "forged"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("扫码已过期，请重新扫码");
        server.verify();
    }

    @Test
    void theScanCodeTurnsIntoOpenIdAndUnionId() {
        WxLoginServiceImpl wxLoginService = webConfigured();
        when(states(wxLoginService).getAndDelete("xiaozhi:wx-web-login:state:s1")).thenReturn("1");
        MockRestServiceServer server = MockRestServiceServer
            .bindTo((RestTemplate) ReflectionTestUtils.getField(wxLoginService, "restTemplate")).build();
        server.expect(requestTo("https://api.weixin.qq.com/sns/oauth2/access_token?appid=web-app&secret=web-secret&code=code-1&grant_type=authorization_code"))
            .andRespond(withSuccess("""
                {"access_token":"at","openid":"web-open","unionid":"union-1","scope":"snsapi_login"}
                """, MediaType.APPLICATION_JSON));

        WechatIdentity identity = wxLoginService.exchangeWebCode("code-1", "s1");

        assertThat(identity).isEqualTo(new WechatIdentity("web-open", "union-1"));
        server.verify();
    }

    @Test
    void aCodeWechatRefusesComesBackWithItsErrorCode() {
        WxLoginServiceImpl wxLoginService = webConfigured();
        when(states(wxLoginService).getAndDelete("xiaozhi:wx-web-login:state:s1")).thenReturn("1");
        MockRestServiceServer server = MockRestServiceServer
            .bindTo((RestTemplate) ReflectionTestUtils.getField(wxLoginService, "restTemplate")).build();
        server.expect(requestTo("https://api.weixin.qq.com/sns/oauth2/access_token?appid=web-app&secret=web-secret&code=code-1&grant_type=authorization_code"))
            .andRespond(withSuccess("""
                {"errcode":40029,"errmsg":"invalid code"}
                """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> wxLoginService.exchangeWebCode("code-1", "s1"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("40029");
    }

    @Test
    void withoutTheWebAppKeysTheEntryTellsItIsNotConfigured() {
        WxLoginServiceImpl wxLoginService = new WxLoginServiceImpl();

        assertThatThrownBy(() -> wxLoginService.webAuthorizeUrl("https://xz.example.com/login/wechat"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("还没有配置微信扫码登录");
    }

    private static WxLoginServiceImpl webConfigured() {
        WxLoginServiceImpl wxLoginService = new WxLoginServiceImpl();
        ReflectionTestUtils.setField(wxLoginService, "webAppid", "web-app");
        ReflectionTestUtils.setField(wxLoginService, "webSecret", "web-secret");
        return wxLoginService;
    }

    @SuppressWarnings("unchecked")
    private static ValueOperations<String, String> states(WxLoginServiceImpl wxLoginService) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        ReflectionTestUtils.setField(wxLoginService, "stringRedisTemplate", redis);
        return ops;
    }
}
