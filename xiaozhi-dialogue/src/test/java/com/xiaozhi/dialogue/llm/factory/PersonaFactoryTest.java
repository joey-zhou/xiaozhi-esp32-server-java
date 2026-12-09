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
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.handler.PersonaCleanup;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.WebSocketSession;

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

/** PersonaFactory 并发幂等装配、换角色/重载/忘记忆/配置变更摘除与 PersonaCleanup 断连收尾不变量 */
@ExtendWith(MockitoExtension.class)
class PersonaFactoryTest {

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
    private WebSocketSession springSession;

    @InjectMocks
    private PersonaFactory personaFactory;

    private WebSocketChatSession session;

    @BeforeEach
    void setUp() {
        lenient().when(springSession.getId()).thenReturn("s1");
        session = new WebSocketChatSession(springSession);
        session.setDevice(device(ROLE_ID));
    }

    @Test
    void concurrentBuildSharesSinglePersonaAndAppliesRolePolicy() throws Exception {
        TtsService tts = mock(TtsService.class);
        when(ttsFactory.getDefaultTtsService()).thenReturn(tts);
        when(ttsFactory.getTtsService(any(RoleBO.class))).thenReturn(tts);
        RoleBO role = role(ROLE_ID);
        role.setInactiveTimeoutSeconds(45);
        when(roleService.getBO(ROLE_ID)).thenReturn(role);

        CountDownLatch assembling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(conversationFactory.initConversation(anyString(), any(), any(), anyString())).thenAnswer(inv -> {
            assembling.countDown();
            release.await(3, TimeUnit.SECONDS);
            return conversation;
        });

        FutureTask<Persona> first = new FutureTask<>(() -> personaFactory.buildPersona(session));
        Thread.ofVirtual().start(first);
        assertThat(assembling.await(3, TimeUnit.SECONDS)).isTrue();
        FutureTask<Persona> second = new FutureTask<>(() -> personaFactory.buildPersona(session));
        Thread secondThread = Thread.ofVirtual().start(second);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (secondThread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        release.countDown();

        Persona persona = first.get(3, TimeUnit.SECONDS);
        assertThat(second.get(3, TimeUnit.SECONDS)).isSameAs(persona);
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
        assertThat(session.getToolsSessionHolder()).isNotNull();
        verify(conversationFactory).initConversation(anyString(), any(), any(), anyString());
        verify(toolRegistrationService).register(any());

        RoleBO updated = role(ROLE_ID);
        updated.setInactiveTimeoutSeconds(99);
        assertThat(personaFactory.buildPersona(session, session.getDevice(), updated)).isSameAs(persona);
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
    }

    @Test
    void switchReloadForgetAndModelChangeRetirePersonasCorrectly() {
        Persona old = installPersona();
        RoleBO newRole = role(2);
        newRole.setInactiveTimeoutSeconds(45);
        newRole.setVadSpeechTh(0.7f);
        when(sessionManager.refreshDevice(session)).thenReturn(device(2));
        when(roleService.getBO(2)).thenReturn(newRole);

        personaFactory.switchRole(session);
        InOrder switchOrder = inOrder(sessionManager, old);
        switchOrder.verify(sessionManager).refreshDevice(session);
        switchOrder.verify(old).endConversation();
        verify(old, never()).interrupt();
        assertThat(session.getPersona()).isNull();
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(45);
        assertThat(session.getVadThresholds()).isEqualTo(VadService.Thresholds.of(newRole));

        Persona forReload = installPersona();
        RoleBO reloadRole = role(ROLE_ID);
        reloadRole.setInactiveTimeoutSeconds(30);
        personaFactory.reloadRole(session, reloadRole);
        verify(forReload, never()).interrupt();
        assertThat(session.getPersona()).isNull();
        assertThat(session.getInactiveTimeoutSeconds()).isEqualTo(30);

        installPersona();
        personaFactory.forgetMemory(session);
        verify(conversation).discard();
        assertThat(session.getPersona()).isNull();

        installPersona();
        session.setDevice(device(ROLE_ID));
        WebSocketSession rawOther = mock(WebSocketSession.class);
        when(rawOther.getId()).thenReturn("s2");
        WebSocketChatSession other = new WebSocketChatSession(rawOther);
        other.setDevice(device(2));
        Persona otherPersona = mock(Persona.class);
        other.getDialogueContext().ensurePersona(() -> otherPersona);
        RoleBO r1 = role(ROLE_ID);
        r1.setModelId(9);
        RoleBO r2 = role(2);
        r2.setModelId(10);
        when(sessionManager.getAllSessions()).thenReturn(List.of(session, other));
        when(roleService.getBO(ROLE_ID)).thenReturn(r1);
        when(roleService.getBO(2)).thenReturn(r2);

        personaFactory.clearPersonasByModelId(9);
        assertThat(session.getPersona()).isNull();
        assertThat(other.getPersona()).isSameAs(otherPersona);
        verifyNoInteractions(otherPersona);
    }

    @Test
    void personaCleanupInterruptsThenFlushesOrStopsBarePlayer() {
        PersonaCleanup cleanup = new PersonaCleanup();
        WebSocketChatSession withPersona = new WebSocketChatSession("s-p");
        Persona p = mock(Persona.class);
        withPersona.getDialogueContext().ensurePersona(() -> p);

        cleanup.cleanup(withPersona);
        InOrder order = inOrder(p);
        order.verify(p).interrupt();
        order.verify(p).endConversation();

        WebSocketChatSession bare = new WebSocketChatSession("s-b");
        Player player = mock(Player.class);
        bare.getDialogueContext().ensurePlayer(() -> player);
        cleanup.cleanup(bare);
        verify(player).stop();
    }

    private Persona installPersona() {
        Persona p = mock(Persona.class);
        lenient().when(p.getConversation()).thenReturn(conversation);
        session.getDialogueContext().ensurePersona(() -> p);
        return p;
    }

    private static DeviceBO device(int roleId) {
        DeviceBO d = new DeviceBO();
        d.setDeviceId("94:a9:90:2b:dd:18");
        d.setUserId(1);
        d.setRoleId(roleId);
        return d;
    }

    private static RoleBO role(int roleId) {
        RoleBO r = new RoleBO();
        r.setRoleId(roleId);
        r.setVoiceName("zh-CN-XiaoxiaoNeural");
        return r;
    }
}
