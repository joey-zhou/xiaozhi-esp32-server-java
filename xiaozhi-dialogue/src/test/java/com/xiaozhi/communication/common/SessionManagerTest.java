package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.server.websocket.WebSocketSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;

/** SessionManager 设备反向索引归属、防旧连接覆盖与残留自愈不变量 */
@ExtendWith(MockitoExtension.class)
class SessionManagerTest {

    private static final String DEVICE_ID = "aa:bb:cc:11:22:33";

    @Mock
    private ApplicationContext applicationContext;
    @Mock
    private DeviceRegistry deviceRegistry;
    @Mock
    private org.springframework.web.socket.WebSocketSession staleSpringSession;
    @Mock
    private org.springframework.web.socket.WebSocketSession freshSpringSession;

    private SessionManager sessionManager;
    private WebSocketSession staleSession;
    private WebSocketSession freshSession;

    @BeforeEach
    void setUp() {
        sessionManager = new SessionManager();
        ReflectionTestUtils.setField(sessionManager, "applicationContext", applicationContext);
        ReflectionTestUtils.setField(sessionManager, "deviceRegistry", deviceRegistry);

        lenient().when(staleSpringSession.getId()).thenReturn("stale-session");
        lenient().when(freshSpringSession.getId()).thenReturn("fresh-session");
        staleSession = new WebSocketSession(staleSpringSession);
        freshSession = new WebSocketSession(freshSpringSession);
    }

    @Test
    void deviceIndexProtectsReconnectedSessionClearsOnOwnCloseAndSelfHeals() {
        register(staleSession);
        register(freshSession);
        sessionManager.removeSession(staleSession.getSessionId());
        assertThat(sessionManager.getSessionByDeviceId(DEVICE_ID)).isSameAs(freshSession);

        sessionManager.removeSession(freshSession.getSessionId());
        assertThat(sessionManager.getSessionByDeviceId(DEVICE_ID)).isNull();
        assertThat(deviceIndex()).doesNotContainKey(DEVICE_ID);

        register(staleSession);
        sessions().remove(staleSession.getSessionId());
        assertThat(sessionManager.getSessionByDeviceId(DEVICE_ID)).isNull();
        assertThat(deviceIndex()).doesNotContainKey(DEVICE_ID);

        sessionManager.registerSession(staleSession.getSessionId(), staleSession);
        sessionManager.registerDevice(staleSession.getSessionId(), new DeviceBO());
        assertThat(deviceIndex()).isEmpty();
    }

    private void register(WebSocketSession session) {
        sessionManager.registerSession(session.getSessionId(), session);
        DeviceBO device = new DeviceBO();
        device.setDeviceId(DEVICE_ID);
        sessionManager.registerDevice(session.getSessionId(), device);
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> deviceIndex() {
        return (Map<String, String>) ReflectionTestUtils.getField(sessionManager, "deviceIdToSessionId");
    }

    @SuppressWarnings("unchecked")
    private Map<String, ?> sessions() {
        return (Map<String, ?>) ReflectionTestUtils.getField(sessionManager, "sessions");
    }
}
