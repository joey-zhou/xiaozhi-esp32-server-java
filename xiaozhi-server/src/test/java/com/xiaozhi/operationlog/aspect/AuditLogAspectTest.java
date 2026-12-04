package com.xiaozhi.operationlog.aspect;

import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.model.bo.OperationLogBO;
import com.xiaozhi.common.model.req.ConfigCreateReq;
import com.xiaozhi.common.model.req.UserLoginReq;
import com.xiaozhi.operationlog.service.OperationLogService;
import com.xiaozhi.server.web.TrustedProxyPolicy;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审计切面核心不变量：可信来源 IP、凭据字段敏感打码及序列化失败不泄明文。
 */
@ExtendWith(MockitoExtension.class)
class AuditLogAspectTest {

    @Mock
    private OperationLogService operationLogService;
    @Mock
    private TrustedProxyPolicy trustedProxyPolicy;
    @Mock
    private ProceedingJoinPoint joinPoint;
    @Mock
    private MethodSignature methodSignature;

    private AuditLogAspect aspect;

    @BeforeEach
    void setUp() {
        RequestContextHolder.resetRequestAttributes();
        aspect = new AuditLogAspect();
        ReflectionTestUtils.setField(aspect, "operationLogService", operationLogService);
        ReflectionTestUtils.setField(aspect, "trustedProxyPolicy", trustedProxyPolicy);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void recordsTrustedClientIpAndMasksLoginPassword() throws Throwable {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/user/login");
        req.addHeader("X-Forwarded-For", "9.9.9.9");
        req.setQueryString("from=web");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
        when(trustedProxyPolicy.resolveClientIp(req)).thenReturn("10.0.0.7");

        OperationLogBO saved = invoke("login", new Class<?>[]{UserLoginReq.class}, new Object[]{loginReq()});
        assertThat(saved.getIp()).isEqualTo("10.0.0.7");
        assertThat(saved.getUrl()).isEqualTo("/api/user/login?from=web");
        assertThat(saved.getMethod()).isEqualTo("POST");
        assertThat(saved.getParams())
            .doesNotContain("hunter2-plain")
            .contains("\"password\":\"" + AuditLogAspect.MASK + "\"", "\"username\":\"joey\"");
    }

    @Test
    void masksConfigCredentialsWhileKeepingAddressAndDropsUnserializableParams() throws Throwable {
        ConfigCreateReq cfg = new ConfigCreateReq();
        cfg.setConfigName("主力模型");
        cfg.setConfigType("llm");
        cfg.setProvider("openai");
        cfg.setApiUrl("https://api.example.com/v1");
        cfg.setApiKey("ak-secret");
        cfg.setApiSecret("as-secret");
        cfg.setAk("ak-val");
        cfg.setSk("sk-val");

        String params = invoke("createConfig", new Class<?>[]{ConfigCreateReq.class}, new Object[]{cfg}).getParams();
        assertThat(params)
            .doesNotContain("ak-secret", "as-secret", "ak-val", "sk-val")
            .contains(
                "\"apiKey\":\"" + AuditLogAspect.MASK + "\"",
                "\"apiSecret\":\"" + AuditLogAspect.MASK + "\"",
                "\"ak\":\"" + AuditLogAspect.MASK + "\"",
                "\"sk\":\"" + AuditLogAspect.MASK + "\"",
                "\"apiUrl\":\"https://api.example.com/v1\"",
                "\"provider\":\"openai\"");

        String failedParams = invoke("explode", new Class<?>[]{Object.class}, new Object[]{new UnserializableArg()}).getParams();
        assertThat(failedParams).isNull();
    }

    private OperationLogBO invoke(String methodName, Class<?>[] types, Object[] args) throws Throwable {
        Method method = AuditedTarget.class.getDeclaredMethod(methodName, types);
        when(joinPoint.getSignature()).thenReturn(methodSignature);
        when(methodSignature.getMethod()).thenReturn(method);
        when(joinPoint.getTarget()).thenReturn(new AuditedTarget());
        lenient().when(joinPoint.getArgs()).thenReturn(args);

        try (MockedStatic<StpUtil> stpUtil = mockStatic(StpUtil.class)) {
            stpUtil.when(StpUtil::isLogin).thenReturn(false);
            aspect.around(joinPoint, method.getAnnotation(AuditLog.class));
        }
        ArgumentCaptor<OperationLogBO> captor = ArgumentCaptor.forClass(OperationLogBO.class);
        verify(operationLogService, atLeastOnce()).saveAsync(captor.capture());
        return captor.getValue();
    }

    private static UserLoginReq loginReq() {
        UserLoginReq req = new UserLoginReq();
        req.setUsername("joey");
        req.setPassword("hunter2-plain");
        return req;
    }

    static class UnserializableArg {
        public String getBoom() {
            throw new IllegalStateException("序列化失败");
        }
    }

    static class AuditedTarget {
        @AuditLog(module = "用户管理", operation = "用户登录")
        public void login(UserLoginReq req) {}

        @AuditLog(module = "配置管理", operation = "创建配置")
        public void createConfig(ConfigCreateReq req) {}

        @AuditLog(module = "测试", operation = "序列化失败")
        public void explode(Object arg) {}
    }
}
