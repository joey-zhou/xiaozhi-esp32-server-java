package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.domain.AbortMessage;
import com.xiaozhi.communication.domain.AudioParams;
import com.xiaozhi.communication.domain.DeviceMcpMessage;
import com.xiaozhi.communication.domain.GoodbyeMessage;
import com.xiaozhi.communication.domain.HelloFeatures;
import com.xiaozhi.communication.domain.HelloMessage;
import com.xiaozhi.communication.domain.ListenMessage;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.domain.ListenState;
import com.xiaozhi.communication.domain.Message;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.DialogueService;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.llm.tool.mcp.device.DeviceMcpService;
import com.xiaozhi.dialogue.runtime.BindingNotifier;
import com.xiaozhi.utils.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MessageHandler 分发不变量：listen 分发与模式保留、告别期白名单，以及未绑定设备委托提示 */
@ExtendWith(MockitoExtension.class)
class MessageHandlerTest {

    private static final String SESSION_ID = "mh-session";
    private static final String DEVICE_ID = "94:a9:90:2b:dd:18";

    @Mock
    private SessionManager sessionManager;
    @Mock
    private DialogueService dialogueService;
    @Mock
    private BindingNotifier bindingNotifier;
    @Mock
    private AecService aecService;
    @Mock
    private DeviceMcpService deviceMcpService;
    @Mock
    private WebSocketSession springSession;

    private MessageHandler handler;
    private WebSocketChatSession session;

    @BeforeEach
    void setUp() {
        handler = new MessageHandler();
        ReflectionTestUtils.setField(handler, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(handler, "dialogueService", dialogueService);
        ReflectionTestUtils.setField(handler, "bindingNotifier", bindingNotifier);
        ReflectionTestUtils.setField(handler, "aecService", aecService);
        ReflectionTestUtils.setField(handler, "deviceMcpService", deviceMcpService);

        lenient().when(springSession.getId()).thenReturn(SESSION_ID);
        lenient().when(springSession.isOpen()).thenReturn(true);
        session = new WebSocketChatSession(springSession);
        lenient().when(sessionManager.getSession(SESSION_ID)).thenReturn(session);
    }

    @Test
    void listenDispatchesAndRetainsModeAcrossStop() {
        handler.handleMessage(listen(ListenState.START, ListenMode.MANUAL, null), SESSION_ID);
        assertThat(session.getMode()).isEqualTo(ListenMode.MANUAL);
        verify(dialogueService).startListening(session);

        // stop 不带 mode 时保留本轮模式
        handler.handleMessage(listen(ListenState.STOP, null, null), SESSION_ID);
        assertThat(session.getMode()).isEqualTo(ListenMode.MANUAL);
        verify(dialogueService).stopListening(session);

        handler.handleMessage(listen(ListenState.DETECT, null, "小智小智"), SESSION_ID);
        verify(dialogueService).detectWakeWord(session, "小智小智");

        handler.handleMessage(listen(ListenState.TEXT, null, "讲个笑话"), SESSION_ID);
        verify(dialogueService).acceptText(session, "讲个笑话");
    }

    @Test
    void farewellBlocksListenAndAllowsAbortMcpAndGoodbye() {
        session.getDialogueContext().beginFarewell();
        handler.handleMessage(listen(ListenState.START, ListenMode.AUTO, null), SESSION_ID);
        assertThat(session.getMode()).isNull();
        verify(dialogueService, never()).startListening(any());

        DeviceMcpMessage response = new DeviceMcpMessage();

        AbortMessage abort = new AbortMessage();
        abort.setReason("user_interrupt");
        handler.handleMessage(abort, SESSION_ID);
        handler.handleMessage(response, SESSION_ID);
        handler.handleMessage(new GoodbyeMessage(), SESSION_ID);

        verify(dialogueService).abortDialogue(session, AbortReason.DEVICE_ABORT);
        verify(deviceMcpService).acceptResponse(session, response);
        verify(sessionManager).closeSession(session);
    }

    @Test
    void unboundDeviceDelegatesToBindingNotifierOnlyWhenSessionOpen() {
        DeviceBO unbound = new DeviceBO();
        unbound.setDeviceId(DEVICE_ID);
        unbound.setType("esp32");

        assertThat(handler.handleUnboundDevice(SESSION_ID, unbound)).isFalse();
        verify(bindingNotifier).notifyUnbound(session, unbound);

        when(springSession.isOpen()).thenReturn(false);
        assertThat(handler.handleUnboundDevice(SESSION_ID, unbound)).isFalse();
        verify(bindingNotifier).notifyUnbound(session, unbound);
    }

    @Test
    void afterHelloCancelsFarewellConfiguresAecAndInitializesMcp() {
        DeviceBO bound = new DeviceBO();
        bound.setDeviceId(DEVICE_ID);
        bound.setRoleId(1);
        session.setDevice(bound);
        session.getDialogueContext().beginFarewell();

        HelloFeatures features = new HelloFeatures();
        features.setAec(true);
        features.setMcp(true);
        AudioParams params = AudioParams.serverCapability();
        HelloMessage hello = new HelloMessage();
        hello.setFeatures(features);
        hello.setAudioParams(params);

        handler.afterHello(session, hello);

        assertThat(session.getDialogueContext().isInFarewell()).isFalse();
        assertThat(session.getDeviceAudioParams()).isSameAs(params);
        verify(aecService).setServerAecRequired(SESSION_ID, true);
        verify(deviceMcpService, timeout(2000)).initialize(session);
    }

    /** 固件把能力写成 null 时按没声明处理，不能在拆箱时抛出去让整条 hello 作废 */
    @Test
    void nullFeatureFlagsCountAsNotDeclared() {
        HelloMessage hello = (HelloMessage) JsonUtil.fromJson(
                "{\"type\":\"hello\",\"features\":{\"mcp\":null,\"aec\":null}}", Message.class);

        handler.afterHello(session, hello);

        assertThat(hello.declaresMcp()).isFalse();
        assertThat(hello.requiresServerAec()).isFalse();
        verify(aecService).setServerAecRequired(SESSION_ID, false);
        verify(deviceMcpService, never()).initialize(any());
    }

    private static ListenMessage listen(ListenState state, ListenMode mode, String text) {
        ListenMessage msg = new ListenMessage();
        msg.setState(state);
        msg.setMode(mode);
        msg.setText(text);
        return msg;
    }
}
