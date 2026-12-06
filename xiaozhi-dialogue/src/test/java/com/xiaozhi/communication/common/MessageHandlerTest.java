package com.xiaozhi.communication.common;

import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.VerifyCodeBO;
import com.xiaozhi.communication.domain.AbortMessage;
import com.xiaozhi.communication.domain.DeviceMcpMessage;
import com.xiaozhi.communication.domain.GoodbyeMessage;
import com.xiaozhi.communication.domain.ListenMessage;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.domain.ListenState;
import com.xiaozhi.communication.domain.mcp.device.initialize.DeviceMcpPayload;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketSession;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.dialogue.DialogueService;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ScheduledPlayer;
import com.xiaozhi.dialogue.runtime.DialogueContext;
import com.xiaozhi.storage.service.StorageService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.AudioUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** MessageHandler 分发不变量：listen 分支与 AEC 顺序、告别期白名单，以及未绑定设备验证码音频存取 */
@ExtendWith(MockitoExtension.class)
class MessageHandlerTest {

    private static final String SESSION_ID = "mh-session";
    private static final String DEVICE_ID = "94:a9:90:2b:dd:18";
    private static final String CODE = "246813";
    private static final String AUDIO_FILE = "8f3ac1d24e1b4f0d9a7c5e6b2d10f4a3.wav";
    private static final String STORED_URL = "https://bucket.cos.example.com/audio/verifycode/" + AUDIO_FILE;

    @TempDir
    Path tempDir;

    @Mock
    private SessionManager sessionManager;
    @Mock
    private DeviceService deviceService;
    @Mock
    private VadService vadService;
    @Mock
    private DialogueService dialogueService;
    @Mock
    private AecService aecService;
    @Mock
    private PersonaFactory personaFactory;
    @Mock
    private TtsServiceFactory ttsFactory;
    @Mock
    private TtsService ttsService;
    @Mock
    private StorageServiceFactory storageServiceFactory;
    @Mock
    private StorageService storageService;
    @Mock
    private MessageSender messageService;
    @Mock
    private Player player;
    @Mock
    private org.springframework.web.socket.WebSocketSession springSession;

    private MessageHandler handler;
    private WebSocketSession session;

    @BeforeEach
    void setUp() {
        handler = new MessageHandler();
        ReflectionTestUtils.setField(handler, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(handler, "deviceService", deviceService);
        ReflectionTestUtils.setField(handler, "vadService", vadService);
        ReflectionTestUtils.setField(handler, "dialogueService", dialogueService);
        ReflectionTestUtils.setField(handler, "aecService", aecService);
        ReflectionTestUtils.setField(handler, "personaFactory", personaFactory);
        ReflectionTestUtils.setField(handler, "ttsFactory", ttsFactory);
        ReflectionTestUtils.setField(handler, "storageServiceFactory", storageServiceFactory);
        ReflectionTestUtils.setField(handler, "runtimePathConfig", new RuntimePathConfig());
        ReflectionTestUtils.setField(handler, "messageService", messageService);

        lenient().when(springSession.getId()).thenReturn(SESSION_ID);
        lenient().when(springSession.isOpen()).thenReturn(true);
        session = new WebSocketSession(springSession);
        session.getDialogueContext().ensurePlayer(() -> player);
        lenient().when(sessionManager.getSession(SESSION_ID)).thenReturn(session);
        lenient().when(ttsFactory.getDefaultTtsService()).thenReturn(ttsService);
        lenient().when(storageServiceFactory.getStorageService()).thenReturn(storageService);
    }

    @Test
    void listenModesStopRetentionDetectAndTextOrderingWork() {
        when(vadService.finishSegment(SESSION_ID)).thenReturn(true);
        handler.handleMessage(listen(ListenState.START, ListenMode.MANUAL, null), SESSION_ID);
        handler.handleMessage(listen(ListenState.STOP, null, null), SESSION_ID);
        assertThat(session.getMode()).isEqualTo(ListenMode.MANUAL);
        verify(vadService).initSession(SESSION_ID, false);
        verify(dialogueService).completeSpeechSegment(session);
        verify(vadService, never()).resetSession(SESSION_ID);

        // 非 LISTENING 或 AUTO 态 stop 取消聆听
        session.transitionTo(DeviceState.SPEAKING);
        session.createAudioStream();
        handler.handleMessage(listen(ListenState.STOP, null, null), SESSION_ID);
        assertThat(session.getAudioSinks()).isNull();
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);
        verify(vadService).resetSession(SESSION_ID);

        session.setMode(ListenMode.AUTO);
        session.transitionTo(DeviceState.LISTENING);
        session.createAudioStream();
        handler.handleMessage(listen(ListenState.STOP, null, null), SESSION_ID);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);

        // Player 未创建时仍可 listen/start 与 detect
        session.setDialogueContext(new DialogueContext());
        handler.handleMessage(listen(ListenState.START, ListenMode.AUTO, null), SESSION_ID);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.LISTENING);

        handler.handleMessage(listen(ListenState.DETECT, null, "小智小智"), SESSION_ID);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.SPEAKING);
        verify(dialogueService, timeout(2000)).handleWakeWord(session, "小智小智");
        InOrder detectOrder = inOrder(aecService, dialogueService);
        detectOrder.verify(aecService).initSession(SESSION_ID);
        detectOrder.verify(dialogueService).handleWakeWord(session, "小智小智");

        handler.handleMessage(listen(ListenState.TEXT, null, "讲个笑话"), SESSION_ID);
        verify(messageService).sendSttMessage(session, "讲个笑话");
        verify(dialogueService, timeout(2000)).handleText(any(), any());
    }

    @Test
    void farewellBlocksListenAndAllowsAbortMcpAndGoodbye() {
        session.getDialogueContext().beginFarewell();
        handler.handleMessage(listen(ListenState.START, ListenMode.AUTO, null), SESSION_ID);
        assertThat(session.getMode()).isNull();
        verify(vadService, never()).initSession(any(), anyBoolean());

        CompletableFuture<DeviceMcpMessage> pending = new CompletableFuture<>();
        session.getDeviceMcpHolder().getMcpPendingRequests().put(7L, pending);
        DeviceMcpMessage response = new DeviceMcpMessage();
        DeviceMcpPayload payload = new DeviceMcpPayload();
        payload.setId(7L);
        response.setPayload(payload);

        AbortMessage abort = new AbortMessage();
        abort.setReason("user_interrupt");
        handler.handleMessage(abort, SESSION_ID);
        handler.handleMessage(response, SESSION_ID);
        handler.handleMessage(new GoodbyeMessage(), SESSION_ID);

        verify(dialogueService).abortDialogue(session, AbortReason.DEVICE_ABORT);
        assertThat(pending).isCompletedWithValue(response);
        verify(sessionManager).closeSession(session);
    }

    @Test
    void unboundDeviceVerifyCodeUploadsReusesAndDegradesGracefully() throws Exception {
        session.setDialogueContext(new DialogueContext());
        when(personaFactory.playerOf(session)).thenAnswer(invocation ->
                session.getDialogueContext().ensurePlayer(() -> new ScheduledPlayer(session, messageService)));
        // 首次生成：合成、上传并落库存储路径
        VerifyCodeBO fresh = verifyCode(null);
        when(deviceService.generateCode(DEVICE_ID, SESSION_ID, "esp32")).thenReturn(fresh);
        Path synthesized = synthesizedAudio();
        when(ttsService.textToSpeech(anyString())).thenReturn(synthesized);
        when(storageService.upload(any(Path.class), anyString())).thenReturn(STORED_URL);

        handler.handleUnboundDevice(SESSION_ID, unboundDevice());

        verify(deviceService, timeout(3000)).updateCodeAudioPath(DEVICE_ID, SESSION_ID, CODE, STORED_URL);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storageService).upload(eq(synthesized), key.capture());
        assertThat(key.getValue()).isEqualTo("audio/verifycode/" + AUDIO_FILE);
        verify(storageServiceFactory, never()).downloadFrom(anyString());
        verify(messageService, timeout(3000)).sendTtsMessage(any(), eq(CODE), eq("sentence_start"));

        // 已有录音走存储下载，不重复合成（换设备 ID 避开 1s 防重入冷却）
        String device2 = "94:a9:90:2b:dd:19";
        VerifyCodeBO existing = verifyCode(device2, STORED_URL);
        when(deviceService.generateCode(device2, SESSION_ID, "esp32")).thenReturn(existing);
        when(storageServiceFactory.downloadFrom(STORED_URL)).thenReturn(Files.readAllBytes(synthesizedAudio()));
        handler.handleUnboundDevice(SESSION_ID, unboundDevice(device2));
        verify(storageServiceFactory, timeout(3000)).downloadFrom(STORED_URL);
        verify(ttsService, times(1)).textToSpeech(anyString());

        // 上传失败仍播报但不写库
        String device3 = "94:a9:90:2b:dd:1a";
        when(deviceService.generateCode(device3, SESSION_ID, "esp32")).thenReturn(verifyCode(device3, null));
        when(ttsService.textToSpeech(anyString())).thenReturn(synthesizedAudio());
        when(storageService.upload(any(Path.class), anyString())).thenThrow(new IOException("存储不可用"));
        handler.handleUnboundDevice(SESSION_ID, unboundDevice(device3));
        verify(messageService, timeout(3000).times(3)).sendTtsMessage(any(), eq(CODE), eq("sentence_start"));
        verify(deviceService, times(1))
                .updateCodeAudioPath(anyString(), anyString(), anyString(), anyString());
    }

    private static ListenMessage listen(ListenState state, ListenMode mode, String text) {
        ListenMessage msg = new ListenMessage();
        msg.setState(state);
        msg.setMode(mode);
        msg.setText(text);
        return msg;
    }

    private static VerifyCodeBO verifyCode(String audioPath) {
        return verifyCode(DEVICE_ID, audioPath);
    }

    private static VerifyCodeBO verifyCode(String deviceId, String audioPath) {
        VerifyCodeBO bo = new VerifyCodeBO();
        bo.setDeviceId(deviceId);
        bo.setCode(CODE);
        bo.setAudioPath(audioPath);
        return bo;
    }

    private static DeviceBO unboundDevice() {
        return unboundDevice(DEVICE_ID);
    }

    private static DeviceBO unboundDevice(String deviceId) {
        DeviceBO d = new DeviceBO();
        d.setDeviceId(deviceId);
        d.setType("esp32");
        return d;
    }

    private Path synthesizedAudio() {
        Path path = tempDir.resolve("audio").resolve(AUDIO_FILE);
        AudioUtils.saveAsWav(path, new byte[3840 * 3]);
        return path;
    }
}
