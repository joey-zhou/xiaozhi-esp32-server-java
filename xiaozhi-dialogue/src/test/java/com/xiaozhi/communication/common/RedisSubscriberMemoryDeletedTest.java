package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MemoryScopeBO;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.utils.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 摘要删了：在线会话开会话时装进提示词的是快照，只有正用着这个角色的会话要丢掉重建。
 * 怎么丢由 PersonaFactory 决定，见 PersonaFactoryLifecycleTest。
 */
class RedisSubscriberMemoryDeletedTest {

    private final SessionManager sessionManager = mock(SessionManager.class);
    private final PersonaFactory personaFactory = mock(PersonaFactory.class);
    private RedisSubscriber subscriber;

    @BeforeEach
    void setUp() {
        subscriber = new RedisSubscriber();
        ReflectionTestUtils.setField(subscriber, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(subscriber, "personaFactory", personaFactory);
    }

    @Test
    void liveSessionOfThatRoleForgetsItsMemory() {
        ChatSession session = sessionWithRole(7);
        when(sessionManager.getSessionByDeviceId("dev-1")).thenReturn(session);

        subscriber.onMemoryDeleted(JsonUtil.toJson(new MemoryScopeBO("dev-1", 7)));

        verify(personaFactory).forgetMemory(session);
    }

    @Test
    void sessionOnAnotherRoleIsLeftAlone() {
        ChatSession session = sessionWithRole(8);
        when(sessionManager.getSessionByDeviceId("dev-1")).thenReturn(session);

        subscriber.onMemoryDeleted(JsonUtil.toJson(new MemoryScopeBO("dev-1", 7)));

        verify(personaFactory, never()).forgetMemory(any());
    }

    private static ChatSession sessionWithRole(int roleId) {
        ChatSession session = mock(ChatSession.class);
        DeviceBO device = new DeviceBO();
        device.setRoleId(roleId);
        when(session.getDevice()).thenReturn(device);
        return session;
    }
}
