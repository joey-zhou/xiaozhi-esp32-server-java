package com.xiaozhi.dialogue.llm.factory;

import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.memory.ConversationFactory;
import com.xiaozhi.ai.stt.SttServiceFactory;
import com.xiaozhi.ai.tool.ToolRegistrationService;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketSession;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Persona 的装与摘：同一会话并发装配只建一次；摘下时在途的一轮不打断，
 * 按缘由决定旧对话是压成摘要、丢掉还是原样留在库里。
 */
@ExtendWith(MockitoExtension.class)
class PersonaFactoryLifecycleTest {

    private static final int ROLE_ID = 1;

    @Mock
    private ConversationFactory conversationFactory;
    @Mock
    private SttServiceFactory sttFactory;
    @Mock
    private TtsServiceFactory ttsFactory;
    @Mock
    private ChatModelFactory chatModelFactory;
    @Mock
    private ToolRegistrationService toolRegistrationService;
    @Mock
    private RoleService roleService;
    @Mock
    private SessionManager sessionManager;
    @Mock
    private MessageSender messageSender;
    @Mock
    private Conversation conversation;
    @Mock
    private org.springframework.web.socket.WebSocketSession springSession;

    @InjectMocks
    private PersonaFactory personaFactory;

    private WebSocketSession session;

    @BeforeEach
    void setUp() {
        lenient().when(springSession.getId()).thenReturn("s1");
        session = new WebSocketSession(springSession);
        session.setDevice(device(ROLE_ID));
    }

    @Test
    void concurrentCallersShareOnePersona() throws Exception {
        stubAssembly();
        CountDownLatch assembling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(conversationFactory.initConversation(anyString(), any(), any(), anyString())).thenAnswer(invocation -> {
            assembling.countDown();
            release.await(3, TimeUnit.SECONDS);
            return conversation;
        });

        FutureTask<Persona> first = new FutureTask<>(() -> personaFactory.buildPersona(session));
        Thread.ofVirtual().start(first);
        assertThat(assembling.await(3, TimeUnit.SECONDS)).isTrue();
        FutureTask<Persona> second = new FutureTask<>(() -> personaFactory.buildPersona(session));
        Thread secondThread = Thread.ofVirtual().start(second);
        awaitParked(secondThread);
        release.countDown();

        Persona persona = first.get(3, TimeUnit.SECONDS);
        assertThat(second.get(3, TimeUnit.SECONDS)).isSameAs(persona);
        assertThat(session.getPersona()).isSameAs(persona);
        verify(conversationFactory).initConversation(anyString(), any(), any(), anyString());
        verify(toolRegistrationService).register(any());
    }

    @Test
    void assemblyAppliesTheRolePolicy() {
        stubAssembly();
        when(conversationFactory.initConversation(anyString(), any(), any(), anyString())).thenReturn(conversation);
        RoleBO role = role(ROLE_ID);
        role.setInactiveTimeoutSeconds(45);

        personaFactory.buildPersona(session, session.getDevice(), role);

        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
        assertThat(session.getToolsSessionHolder()).isNotNull();
    }

    @Test
    void anExistingPersonaIsReturnedWithoutTouchingTheSession() {
        Persona existing = installPersona();
        RoleBO role = role(ROLE_ID);
        role.setInactiveTimeoutSeconds(45);

        assertThat(personaFactory.buildPersona(session, session.getDevice(), role)).isSameAs(existing);

        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(RoleBO.DEFAULT_INACTIVE_TIMEOUT_SECONDS);
        verifyNoInteractions(conversationFactory);
    }

    @Test
    void switchingRoleRefreshesTheDeviceBeforeRetiringAndSummarizesTheOldConversation() {
        Persona old = installPersona();
        RoleBO role = role(2);
        role.setInactiveTimeoutSeconds(45);
        when(sessionManager.refreshDevice(session)).thenReturn(device(2));
        when(roleService.getBO(2)).thenReturn(role);

        personaFactory.switchRole(session);

        InOrder order = inOrder(sessionManager, conversation);
        order.verify(sessionManager).refreshDevice(session);
        order.verify(conversation).flush();
        verify(conversation, never()).discard();
        verify(old, never()).interrupt();
        assertThat(session.getPersona()).isNull();
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
    }

    @Test
    void reloadingTheRoleOnlyDetaches() {
        Persona old = installPersona();
        RoleBO role = role(ROLE_ID);
        role.setInactiveTimeoutSeconds(45);

        personaFactory.reloadRole(session, role);

        // 同一个角色的历史下一句从库里接着加载，不压摘要也不清
        verifyNoInteractions(conversation);
        verify(old, never()).interrupt();
        assertThat(session.getPersona()).isNull();
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
    }

    @Test
    void forgettingMemoryDiscardsInsteadOfSummarizing() {
        installPersona();

        personaFactory.forgetMemory(session);

        verify(conversation).discard();
        verify(conversation, never()).flush();
        assertThat(session.getPersona()).isNull();
    }

    @Test
    void modelConfigChangeDetachesOnlyTheRolesUsingIt() {
        installPersona();
        WebSocketSession other = otherSession();
        other.setDevice(device(2));
        Persona otherPersona = mock(Persona.class);
        other.getDialogueContext().ensurePersona(() -> otherPersona);
        RoleBO using = role(ROLE_ID);
        using.setModelId(9);
        RoleBO notUsing = role(2);
        notUsing.setModelId(10);
        when(sessionManager.getAllSessions()).thenReturn(List.of(session, other));
        when(roleService.getBO(ROLE_ID)).thenReturn(using);
        when(roleService.getBO(2)).thenReturn(notUsing);

        personaFactory.clearPersonasByModelId(9);

        assertThat(session.getPersona()).isNull();
        assertThat(other.getPersona()).isSameAs(otherPersona);
        verifyNoInteractions(conversation);
    }

    private void stubAssembly() {
        TtsService tts = mock(TtsService.class);
        lenient().when(ttsFactory.getDefaultTtsService()).thenReturn(tts);
        lenient().when(ttsFactory.getTtsService(any(RoleBO.class))).thenReturn(tts);
        lenient().when(roleService.getBO(ROLE_ID)).thenReturn(role(ROLE_ID));
    }

    private Persona installPersona() {
        Persona persona = mock(Persona.class);
        lenient().when(persona.getConversation()).thenReturn(conversation);
        session.getDialogueContext().ensurePersona(() -> persona);
        return persona;
    }

    private WebSocketSession otherSession() {
        org.springframework.web.socket.WebSocketSession raw = mock(org.springframework.web.socket.WebSocketSession.class);
        when(raw.getId()).thenReturn("s2");
        return new WebSocketSession(raw);
    }

    /** 等第二个调用方停在装配锁上，再放第一个走完 */
    private static void awaitParked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.WAITING);
    }

    private static DeviceBO device(int roleId) {
        DeviceBO device = new DeviceBO();
        device.setDeviceId("94:a9:90:2b:dd:18");
        device.setUserId(1);
        device.setRoleId(roleId);
        return device;
    }

    private static RoleBO role(int roleId) {
        RoleBO role = new RoleBO();
        role.setRoleId(roleId);
        role.setVoiceName("zh-CN-XiaoxiaoNeural");
        return role;
    }
}
