package com.xiaozhi.communication.common;

import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MemoryScopeBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** RedisSubscriber 跨实例广播路由（凭据/角色/记忆/会话关闭）与 RedisBroadcast 载荷契约 */
class RedisSubscriberTest {

    private StringRedisTemplate redis;
    private DeviceRegistry deviceRegistry;
    private SessionManager sessionManager;
    private StorageServiceFactory storageServiceFactory;
    private ConfigService configService;
    private PersonaFactory personaFactory;
    private ChatModelFactory chatModelFactory;
    private ProviderTokenClient tokenClient;
    private RoleService roleService;
    private VadService vadService;
    private RedisBroadcast broadcast;
    private RedisSubscriber subscriber;

    @BeforeEach
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        deviceRegistry = mock(DeviceRegistry.class);
        sessionManager = mock(SessionManager.class);
        storageServiceFactory = mock(StorageServiceFactory.class);
        configService = mock(ConfigService.class);
        personaFactory = mock(PersonaFactory.class);
        chatModelFactory = mock(ChatModelFactory.class);
        tokenClient = mock(ProviderTokenClient.class);
        roleService = mock(RoleService.class);
        vadService = mock(VadService.class);

        broadcast = new RedisBroadcast();
        ReflectionTestUtils.setField(broadcast, "stringRedisTemplate", redis);

        subscriber = new RedisSubscriber();
        ReflectionTestUtils.setField(subscriber, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(subscriber, "deviceRegistry", deviceRegistry);
        ReflectionTestUtils.setField(subscriber, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(subscriber, "storageServiceFactory", storageServiceFactory);
        ReflectionTestUtils.setField(subscriber, "configService", configService);
        ReflectionTestUtils.setField(subscriber, "personaFactory", personaFactory);
        ReflectionTestUtils.setField(subscriber, "chatModelFactory", chatModelFactory);
        ReflectionTestUtils.setField(subscriber, "tokenClient", tokenClient);
        ReflectionTestUtils.setField(subscriber, "roleService", roleService);
        ReflectionTestUtils.setField(subscriber, "vadService", vadService);
    }

    @Test
    void agentCredentialAndConfigChangeBroadcastsInvalidateAffectedCaches() {
        ConfigBO cred = new ConfigBO().setConfigId(5).setUserId(7).setConfigType("agent").setProvider("coze");
        when(configService.getBO(5)).thenReturn(cred);
        when(configService.listAgentModels(cred)).thenReturn(List.of(
                new ConfigBO().setConfigId(20), new ConfigBO().setConfigId(21)));

        subscriber.onConfigChanged("{\"configType\":\"agent\",\"configId\":5}");
        verify(personaFactory).clearPersonasByModelId(20);
        verify(personaFactory).clearPersonasByModelId(21);
        verify(chatModelFactory).removeCache(20);
        verify(chatModelFactory).removeCache(21);
        verify(tokenClient).removeCache(5);

        broadcast.configChanged("oss", 12);
        subscriber.onConfigChanged(publishedOn(RedisBroadcast.CHANNEL_CONFIG_CHANGED));
        verify(storageServiceFactory).refresh();

        broadcast.configChanged("stt", 34);
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(redis, times(2))
                .convertAndSend(eq(RedisBroadcast.CHANNEL_CONFIG_CHANGED), captor.capture());
        subscriber.onConfigChanged((String) captor.getAllValues().getLast());
        verify(configService).getBO(34);
    }

    @Test
    void roleUpdateReloadsOnlyMatchingSessionsAndRefreshesVadThresholds() {
        RoleBO role = new RoleBO();
        role.setRoleId(7);
        when(roleService.getBO(7)).thenReturn(role);

        ChatSession matched = sessionWithRole("s-1", 7);
        VadService.Thresholds thresholds = VadService.Thresholds.of(role);
        when(matched.getVadThresholds()).thenReturn(thresholds);
        ChatSession other = sessionWithRole("s-2", 8);
        when(sessionManager.getAllSessions()).thenReturn(List.of(matched, other));

        subscriber.onRoleUpdated("7");

        verify(personaFactory).reloadRole(matched, role);
        verify(vadService).updateThresholds("s-1", thresholds);
        verify(personaFactory, never()).reloadRole(eq(other), any());
        verify(vadService, never()).updateThresholds(eq("s-2"), any());
    }

    @Test
    void memoryDeletedAndCloseSessionHonorRoleScopeAndExcludeSessionId() {
        ChatSession match = sessionWithRole("s-new", 7);
        ChatSession otherRole = sessionWithRole("s-other", 8);
        when(sessionManager.getSessionByDeviceId("dev-1")).thenReturn(otherRole, match);

        subscriber.onMemoryDeleted(JsonUtil.toJson(new MemoryScopeBO("dev-1", 7)));
        verify(personaFactory, never()).forgetMemory(any());

        broadcast.memoryDeleted("dev-1", 7);
        subscriber.onMemoryDeleted(publishedOn(RedisBroadcast.CHANNEL_MEMORY_DELETED));
        verify(personaFactory).forgetMemory(match);

        broadcast.closeDeviceSession("dev-1", "s-new");
        String closeMsg = publishedOn(RedisBroadcast.CHANNEL_CLOSE_SESSION);
        when(sessionManager.getSessionByDeviceId("dev-1")).thenReturn(match, otherRole);
        subscriber.onCloseSession(closeMsg);
        verify(sessionManager, never()).closeSession(match);
        subscriber.onCloseSession(closeMsg);
        verify(sessionManager).closeSession(otherRole);
    }

    private String publishedOn(String channel) {
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(redis).convertAndSend(eq(channel), payload.capture());
        return (String) payload.getValue();
    }

    private static ChatSession sessionWithRole(String sessionId, int roleId) {
        ChatSession session = mock(ChatSession.class);
        DeviceBO device = new DeviceBO();
        device.setRoleId(roleId);
        when(session.getSessionId()).thenReturn(sessionId);
        when(session.getDevice()).thenReturn(device);
        return session;
    }
}
