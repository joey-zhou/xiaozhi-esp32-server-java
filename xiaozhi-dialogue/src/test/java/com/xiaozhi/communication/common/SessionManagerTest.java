package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.device.service.DeviceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SessionManager 设备反向索引归属、防旧连接覆盖与残留自愈不变量 */
@ExtendWith(MockitoExtension.class)
class SessionManagerTest {

    private static final String DEVICE_ID = "aa:bb:cc:11:22:33";

    @Mock
    private ApplicationContext applicationContext;
    @Mock
    private DeviceService deviceService;
    @Mock
    private DeviceRegistry deviceRegistry;
    @Mock
    private WebSocketSession staleSpringSession;
    @Mock
    private WebSocketSession freshSpringSession;

    private SessionManager sessionManager;
    private WebSocketChatSession staleSession;
    private WebSocketChatSession freshSession;

    @BeforeEach
    void setUp() {
        sessionManager = new SessionManager();
        ReflectionTestUtils.setField(sessionManager, "applicationContext", applicationContext);
        ReflectionTestUtils.setField(sessionManager, "deviceService", deviceService);
        ReflectionTestUtils.setField(sessionManager, "deviceRegistry", deviceRegistry);

        lenient().when(staleSpringSession.getId()).thenReturn("stale-session");
        lenient().when(freshSpringSession.getId()).thenReturn("fresh-session");
        staleSession = new WebSocketChatSession(staleSpringSession);
        freshSession = new WebSocketChatSession(freshSpringSession);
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

        // 库里查不到的未知设备建空壳并登记索引，供验证码流程取设备号
        when(deviceService.getBO("unknown-dev")).thenReturn(null);
        sessionManager.registerSession(staleSession.getSessionId(), staleSession);
        DeviceBO shell = sessionManager.registerDevice(staleSession, "unknown-dev");
        assertThat(shell.getDeviceId()).isEqualTo("unknown-dev");
        assertThat(shell.getRoleId()).isNull();
        assertThat(sessionManager.getSessionByDeviceId("unknown-dev")).isSameAs(staleSession);
    }

    @Test
    void updateDeviceStateWritesForCurrentSessionAndSkipsStaleOrShutdown() {
        register(staleSession);
        register(freshSession);

        // 旧会话写状态被新会话挡住
        sessionManager.updateDeviceState(staleSession, DeviceBO.DEVICE_STATE_OFFLINE);
        verify(deviceService, after(100).never()).updateState(DEVICE_ID, DeviceBO.DEVICE_STATE_OFFLINE);

        // 当前会话正常写库
        sessionManager.updateDeviceState(freshSession, DeviceBO.DEVICE_STATE_ONLINE);
        verify(deviceService, timeout(2000)).updateState(DEVICE_ID, DeviceBO.DEVICE_STATE_ONLINE);

        // 停机后跳过写库
        sessionManager.onContextClosed();
        sessionManager.updateDeviceState(freshSession, DeviceBO.DEVICE_STATE_OFFLINE);
        verify(deviceService, after(100).never()).updateState(anyString(), eq(DeviceBO.DEVICE_STATE_OFFLINE));
    }

    private void register(WebSocketChatSession session) {
        DeviceBO device = new DeviceBO();
        device.setDeviceId(DEVICE_ID);
        when(deviceService.getBO(DEVICE_ID)).thenReturn(device);
        sessionManager.registerSession(session.getSessionId(), session);
        sessionManager.registerDevice(session, DEVICE_ID);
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
