package com.xiaozhi.user;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.exception.UnauthorizedException;
import com.xiaozhi.common.exception.UserPasswordNotMatchException;
import com.xiaozhi.common.model.bo.UserAuthBO;
import com.xiaozhi.common.model.bo.UserBO;
import com.xiaozhi.common.model.req.UserResetPasswordReq;
import com.xiaozhi.common.model.req.UserUpdateReq;
import com.xiaozhi.common.model.resp.LoginResp;
import com.xiaozhi.common.model.resp.UserResp;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.security.service.AuthenticationService;
import com.xiaozhi.template.service.TemplateService;
import com.xiaozhi.user.convert.UserConvert;
import com.xiaozhi.user.service.UserService;
import com.xiaozhi.user.service.WxLoginService;
import com.xiaozhi.user.service.WxLoginService.WechatIdentity;
import com.xiaozhi.userauth.service.UserAuthService;
import com.xiaozhi.verifycode.service.VerifyCodeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mapstruct.factory.Mappers;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户核心编排：防枚举密码登录与重置、手机号/微信自动建号与回滚、签发令牌与禁用踢下线、资料局部更新。
 */
@ExtendWith(MockitoExtension.class)
class UserAppServiceTest {

    private static final LocalDateTime UPDATED_AT = LocalDateTime.of(2026, 9, 5, 12, 0);

    @Mock
    private UserService userService;
    @Mock
    private RoleService roleService;
    @Mock
    private TemplateService templateService;
    @Mock
    private DeviceService deviceService;
    @Mock
    private AuthenticationService authenticationService;
    @Mock
    private UserAuthService userAuthService;
    @Mock
    private VerifyCodeService verifyCodeService;
    @Mock
    private WxLoginService wxLoginService;
    @Mock
    private UserAppService transactionalProxy;

    private UserAppService service;

    @BeforeEach
    void setUp() {
        service = spy(new UserAppService());
        ReflectionTestUtils.setField(service, "userService", userService);
        ReflectionTestUtils.setField(service, "userConvert", Mappers.getMapper(UserConvert.class));
        ReflectionTestUtils.setField(service, "roleService", roleService);
        ReflectionTestUtils.setField(service, "templateService", templateService);
        ReflectionTestUtils.setField(service, "deviceService", deviceService);
        ReflectionTestUtils.setField(service, "authenticationService", authenticationService);
        ReflectionTestUtils.setField(service, "userAuthService", userAuthService);
        ReflectionTestUtils.setField(service, "verifyCodeService", verifyCodeService);
        ReflectionTestUtils.setField(service, "wxLoginService", wxLoginService);
        ReflectionTestUtils.setField(service, "self", transactionalProxy);
        lenient().when(authenticationService.encryptPassword(anyString())).thenReturn("encoded");
    }

    @Test
    void passwordLoginHidesAccountExistenceAndDisabledStateOnWrongPassword() {
        UserPasswordNotMatchException unknown = catchThrowableOfType(UserPasswordNotMatchException.class,
            () -> service.login("nobody", "secret"));
        UserBO existing = user(7);
        when(userService.getByUsername("alice")).thenReturn(existing);
        when(authenticationService.isPasswordValid("wrong", "hash")).thenReturn(false);
        UserPasswordNotMatchException wrong = catchThrowableOfType(UserPasswordNotMatchException.class,
            () -> service.login("alice", "wrong"));

        assertThat(unknown).hasMessage("账号或密码错误");
        assertThat(wrong).hasMessage(unknown.getMessage());
        verify(authenticationService).isPasswordValid(eq("secret"), anyString());
        verify(userService, never()).requireEnabled(any());

        when(verifyCodeService.consumeByAccount("nobody@example.com", "123456")).thenReturn(true);
        UserResetPasswordReq resetReq = new UserResetPasswordReq();
        resetReq.setEmail("nobody@example.com");
        resetReq.setCode("123456");
        resetReq.setPassword("new-pass");
        assertThatThrownBy(() -> service.resetPassword(resetReq)).hasMessage("验证码错误或已过期");
    }

    @Test
    void telAndWechatLoginProvisionDefaultsReuseExistingAndAbortOnAuthFailure() {
        // 手机号复用已有账号与拦截禁用账号
        UserBO existing = user(7);
        when(userService.getByTel("13800000000")).thenReturn(existing);
        assertThat(service.loginByTel("13800000000")).isSameAs(existing);
        verify(userService).requireEnabled(existing);

        doThrow(new UnauthorizedException("账号已被禁用")).when(userService).requireEnabled(existing);
        assertThatThrownBy(() -> service.loginByTel("13800000000")).isInstanceOf(UnauthorizedException.class);
        verify(userService, never()).create(any());

        // 手机号自动建号及短号兼容
        UserBO created = user(7);
        when(userService.getByTel("13900001234")).thenReturn(null);
        when(userService.create(any(UserBO.class))).thenReturn(created);
        when(roleService.copyDefaultRole(1, 7)).thenReturn(11);
        assertThat(service.loginByTel("13900001234").getUserId()).isEqualTo(7);
        verify(templateService).copyTemplates(1, 7);
        verify(deviceService).registerWebChat(7, 11);

        // 微信首次登录建号写授权，同 unionId 跨应用归并同一用户，授权写入失败透传回滚
        when(userAuthService.getByOpenIdAndPlatform("0123456789abcdefghij", "wechat")).thenReturn(null);
        UserAppService.WechatLogin wx = service.loginByWechat("wechat", "0123456789abcdefghij", "union-1", "{\"n\":1}");
        assertThat(wx.newUser()).isTrue();
        ArgumentCaptor<UserAuthBO> auth = ArgumentCaptor.forClass(UserAuthBO.class);
        verify(userAuthService).create(auth.capture());
        assertThat(auth.getValue().getPlatform()).isEqualTo("wechat");
        assertThat(auth.getValue().getUnionId()).isEqualTo("union-1");

        // 网页扫码命中已有小程序 unionId 时不新建用户，补一条 wechat_web 绑定
        UserBO joined = user(8);
        UserAuthBO sibling = new UserAuthBO();
        sibling.setUserId(8);
        sibling.setPlatform("wechat");
        UserAuthBO webBinding = new UserAuthBO();
        webBinding.setUserId(8);
        when(userAuthService.getByOpenIdAndPlatform("web-open", "wechat_web")).thenReturn(null);
        when(userAuthService.getByUnionId("union-join")).thenReturn(sibling);
        when(userAuthService.create(any())).thenReturn(webBinding);
        when(userService.getBO(8)).thenReturn(joined);
        UserAppService.WechatLogin joinedResult = service.loginByWechat("wechat_web", "web-open", "union-join", "{}");
        assertThat(joinedResult.user()).isSameAs(joined);
        assertThat(joinedResult.newUser()).isFalse();
        verify(userAuthService, times(2)).create(auth.capture());
        assertThat(auth.getValue())
            .extracting(UserAuthBO::getUserId, UserAuthBO::getPlatform, UserAuthBO::getOpenId, UserAuthBO::getUnionId)
            .containsExactly(8, "wechat_web", "web-open", "union-join");

        UserAuthBO broken = new UserAuthBO();
        broken.setUserId(99);
        when(userAuthService.getByOpenIdAndPlatform("missing-user", "wechat")).thenReturn(broken);
        when(userService.getBO(99)).thenReturn(null);
        assertThatThrownBy(() -> service.loginByWechat("wechat", "missing-user", null, "{}"))
            .isInstanceOf(ResourceNotFoundException.class);

        when(userAuthService.getByOpenIdAndPlatform("boom", "wechat")).thenReturn(null);
        when(userAuthService.create(any())).thenThrow(new IllegalStateException("唯一键冲突"));
        assertThatThrownBy(() -> service.loginByWechat("wechat", "boom", null, "{}"))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void signInRoutesThroughProxyRevokesTokenOnDisableAndRejectsDeletedSession() {
        when(userService.getByUsername("alice")).thenReturn(user(3));
        when(authenticationService.isPasswordValid("secret", "hash")).thenReturn(true);
        doReturn(LoginResp.builder().userId(3).isNewUser(false).build()).when(service).buildLoginResp(3, "tk", false);
        doReturn(LoginResp.builder().userId(4).isNewUser(false).build()).when(service).buildLoginResp(4, "tk", false);
        doReturn(LoginResp.builder().userId(5).isNewUser(true).build()).when(service).buildLoginResp(5, "tk", true);
        doReturn(null).when(service).buildLoginResp(6, "tk", false);

        when(verifyCodeService.consumeByAccount("13800138000", "000000")).thenReturn(false);
        when(verifyCodeService.consumeByAccount("13800138000", "123456")).thenReturn(true);
        when(transactionalProxy.loginByTel("13800138000")).thenReturn(user(4));
        when(wxLoginService.getWxLoginInfo("code")).thenReturn(Map.of("openid", "o1", "unionid", "u1"));
        when(transactionalProxy.loginByWechat(eq("wechat"), eq("o1"), eq("u1"), contains("\"openid\":\"o1\"")))
            .thenReturn(new UserAppService.WechatLogin(user(5), true));
        when(wxLoginService.exchangeWebCode("web-code", "s1")).thenReturn(new WechatIdentity("wo1", "u1"));
        when(transactionalProxy.loginByWechat(eq("wechat_web"), eq("wo1"), eq("u1"), contains("\"openId\":\"wo1\"")))
            .thenReturn(new UserAppService.WechatLogin(user(5), true));
        when(wxLoginService.getWxLoginInfo("empty")).thenReturn(Map.of());
        when(transactionalProxy.updateState(2, UserBO.STATE_DISABLED)).thenReturn(new UserResp());

        try (MockedStatic<StpUtil> stp = mockStatic(StpUtil.class)) {
            stp.when(StpUtil::getTokenValue).thenReturn("tk");
            stp.when(StpUtil::getLoginType).thenReturn("login");

            assertThat(service.signIn("alice", "secret", "10.0.0.7").getUserId()).isEqualTo(3);
            stp.verify(() -> StpUtil.login(eq(3), anyLong()));
            verify(userService).recordLogin(3, "10.0.0.7");
            verify(userService, never()).update(any());

            assertThatThrownBy(() -> service.signInByTel("13800138000", "000000", "10.0.0.7"))
                .hasMessage("验证码错误或已过期");
            assertThat(service.signInByTel("13800138000", "123456", "10.0.0.7").getUserId()).isEqualTo(4);
            assertThat(service.signInByWechat("code", "10.0.0.7").getIsNewUser()).isTrue();
            assertThat(service.signInByWechatWeb("web-code", "s1", "10.0.0.7").getIsNewUser()).isTrue();
            assertThatThrownBy(() -> service.signInByWechat("empty", "10.0.0.7"))
                .isInstanceOf(OperationFailedException.class);

            assertThatThrownBy(() -> service.changeState(1, 1, UserBO.STATE_DISABLED))
                .isInstanceOf(IllegalArgumentException.class);
            service.changeState(1, 2, UserBO.STATE_DISABLED);
            stp.verify(() -> StpUtil.logout(2));

            assertThatThrownBy(() -> service.currentLogin(6)).isInstanceOf(NotLoginException.class);
        }
    }

    @Test
    void updateAndUpdateStateReturnPersistedFieldsWithoutExtraRead() {
        UserBO stored = user(7);
        stored.setName("爱丽丝");
        stored.setEmail("alice@example.com");
        stored.setTel("13800000000");
        stored.setLoginIp("10.0.0.8");
        when(userService.getBO(7)).thenReturn(stored);
        when(userService.update(any(UserBO.class))).thenAnswer(inv -> {
            UserBO changes = inv.getArgument(0);
            UserBO persisted = user(7);
            persisted.setName(changes.getName() != null ? changes.getName() : stored.getName());
            persisted.setEmail(stored.getEmail());
            persisted.setState(changes.getState() != null ? changes.getState() : stored.getState());
            persisted.setUpdateTime(UPDATED_AT);
            return persisted;
        });

        // 读到的资料可能是缓存里的旧快照，只带本次改的字段交给 userService.update，避免盖掉期间的禁用、改密与登录记录
        UserUpdateReq patch = new UserUpdateReq();
        patch.setName("新名字");
        UserResp updated = service.update(7, patch);
        ArgumentCaptor<UserBO> changes = ArgumentCaptor.forClass(UserBO.class);
        verify(userService).update(changes.capture());
        assertThat(changes.getValue().getUserId()).isEqualTo(7);
        assertThat(changes.getValue().getName()).isEqualTo("新名字");
        assertThat(changes.getValue().getState()).isNull();
        assertThat(changes.getValue().getPassword()).isNull();
        assertThat(changes.getValue().getLoginIp()).isNull();
        assertThat(changes.getValue().getUsername()).isNull();
        assertThat(updated.getName()).isEqualTo("新名字");
        assertThat(updated.getEmail()).isEqualTo("alice@example.com");
        assertThat(updated.getUpdateTime()).isEqualTo(UPDATED_AT);
        verify(userService, times(1)).getBO(7);

        // 改密核对库里原密码并仅下发新密文，原密码错误直接拒绝
        when(authenticationService.isPasswordValid("old-secret", "hash")).thenReturn(true);
        when(authenticationService.encryptPassword("new-secret")).thenReturn("new-cipher");
        UserUpdateReq pwdReq = new UserUpdateReq();
        pwdReq.setOldPassword("old-secret");
        pwdReq.setPassword("new-secret");
        service.update(7, pwdReq);
        verify(userService, times(2)).update(changes.capture());
        assertThat(changes.getValue().getPassword()).isEqualTo("new-cipher");
        assertThat(changes.getValue().getName()).isNull();

        when(authenticationService.isPasswordValid("guess", "hash")).thenReturn(false);
        UserUpdateReq wrongPwd = new UserUpdateReq();
        wrongPwd.setOldPassword("guess");
        wrongPwd.setPassword("new-secret");
        assertThatThrownBy(() -> service.update(7, wrongPwd))
            .isInstanceOf(UserPasswordNotMatchException.class);
        verify(userService, times(2)).update(any());

        UserResp disabled = service.updateState(7, UserBO.STATE_DISABLED);
        assertThat(disabled.getState()).isEqualTo(UserBO.STATE_DISABLED);

        when(userService.getBO(9)).thenReturn(null);
        assertThatThrownBy(() -> service.updateState(9, UserBO.STATE_DISABLED))
            .isInstanceOf(ResourceNotFoundException.class);
    }

    private static UserBO user(int id) {
        UserBO u = new UserBO();
        u.setUserId(id);
        u.setUsername("alice");
        u.setPassword("hash");
        u.setState(UserBO.STATE_ENABLED);
        u.setIsAdmin(UserBO.ADMIN_NO);
        return u;
    }
}
