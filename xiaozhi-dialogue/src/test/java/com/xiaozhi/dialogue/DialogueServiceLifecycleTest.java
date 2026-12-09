package com.xiaozhi.dialogue;

import com.xiaozhi.ai.llm.service.AddresseeClassifier;
import com.xiaozhi.ai.llm.service.AddresseeClassifier.Verdict;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.audio.VadService.VadResult;
import com.xiaozhi.dialogue.audio.VadService.VadStatus;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.event.ChatAbortedEvent;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.IntentService;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.SpeechTurn;
import com.xiaozhi.dialogue.runtime.UserSpeechAudio;
import com.xiaozhi.storage.service.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DialogueService 聆听生命周期、打断裁决、作废轮次状态释放与故障上报不变量 */
@ExtendWith(MockitoExtension.class)
class DialogueServiceLifecycleTest {

    private static final String SESSION_ID = "life-session";
    private static final Duration AWAIT = Duration.ofSeconds(3);

    @TempDir
    Path tempDir;

    @Mock
    private VadService vadService;
    @Mock
    private AecService aecService;
    @Mock
    private SessionManager sessionManager;
    @Mock
    private IntentService intentService;
    @Mock
    private AddresseeClassifier addresseeClassifier;
    @Mock
    private MessageSender messageService;
    @Mock
    private StorageServiceFactory storageServiceFactory;
    @Mock
    private FaultNotifier faultNotifier;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private PersonaFactory personaFactory;
    @Mock
    private Persona persona;
    @Mock
    private SttService sttService;
    @Mock
    private Player player;
    @Mock
    private WebSocketSession springSession;

    @Spy
    private RuntimePathConfig runtimePathConfig = new RuntimePathConfig();

    @InjectMocks
    private DialogueService dialogueService;

    private WebSocketChatSession session;

    @BeforeEach
    void setUp() {
        runtimePathConfig.setDataDir(tempDir.toString());
        lenient().when(springSession.getId()).thenReturn(SESSION_ID);
        session = spy(new WebSocketChatSession(springSession));
        DeviceBO dev = new DeviceBO();
        dev.setDeviceId("dev-1");
        dev.setRoleId(1);
        dev.setUserId(1);
        session.setDevice(dev);
        session.setMode(ListenMode.AUTO);
        session.getDialogueContext().ensurePersona(() -> persona);
        session.getDialogueContext().ensurePlayer(() -> player);
        lenient().when(personaFactory.buildPersona(session)).thenAnswer(i -> session.getPersona());
        lenient().when(personaFactory.playerOf(session)).thenReturn(player);
        lenient().when(persona.getSttService()).thenReturn(sttService);
        lenient().when(persona.getPlayer()).thenReturn(player);
        lenient().when(sttService.getProviderName()).thenReturn("fake-stt");
        lenient().when(vadService.getPcmData(SESSION_ID)).thenReturn(List.of(frame()));
    }

    @AfterEach
    void awaitUserAudio() {
        SpeechTurn speech = session.getDialogueContext().getSpeechTurn();
        UserSpeechAudio audio = speech != null ? speech.audio() : null;
        if (audio != null) {
            audio.awaitStoredPath(AWAIT);
        }
    }

    @Test
    void listenLifecycleAndWakeWordWork() {
        // 手动模式开始聆听后，正在说时停止只收句不重置 VAD
        session.setMode(ListenMode.MANUAL);
        when(vadService.finishSegment(SESSION_ID)).thenReturn(true);
        dialogueService.startListening(session);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.LISTENING);
        verify(vadService).initSession(eq(SESSION_ID), eq(false), any());
        verify(aecService).initSession(SESSION_ID);

        dialogueService.stopListening(session);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.THINKING);
        verify(vadService, never()).resetSession(SESSION_ID);

        // 非 LISTENING 或 AUTO 态停止均取消聆听并回 IDLE
        session.transitionTo(DeviceState.SPEAKING);
        session.createAudioStream();
        dialogueService.stopListening(session);
        assertThat(session.getAudioSinks()).isNull();
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);
        verify(vadService).resetSession(SESSION_ID);

        session.setMode(ListenMode.AUTO);
        session.transitionTo(DeviceState.LISTENING);
        session.createAudioStream();
        dialogueService.stopListening(session);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);

        // Player 未创建时仍可开始聆听并响应唤醒词，且 AEC 先于唤醒执行
        WebSocketChatSession bare = new WebSocketChatSession(springSession);
        bare.setDevice(session.getDevice());
        bare.setMode(ListenMode.AUTO);
        when(personaFactory.buildPersona(bare)).thenReturn(persona);
        clearInvocations(aecService);
        dialogueService.startListening(bare);
        assertThat(bare.getDeviceState()).isEqualTo(DeviceState.LISTENING);
        verify(vadService).initSession(eq(SESSION_ID), eq(true), any());

        clearInvocations(aecService);
        dialogueService.detectWakeWord(bare, "小智小智");
        assertThat(bare.getDeviceState()).isEqualTo(DeviceState.SPEAKING);
        verify(persona, timeout(2000)).chat("小智小智", false);
        InOrder wakeOrder = inOrder(aecService, persona);
        wakeOrder.verify(aecService).initSession(SESSION_ID);
        wakeOrder.verify(persona).chat("小智小智", false);
    }

    @Test
    void acceptTextAbortsPlaybackSendsSttAndRepliesAsync() {
        dialogueService.acceptText(session, "讲个笑话");

        verify(player).abort();
        verify(session).markActive();
        verify(messageService).sendSttMessage(session, "讲个笑话");
        ArgumentCaptor<UserMessage> msg = ArgumentCaptor.forClass(UserMessage.class);
        verify(persona, timeout(2000)).chat(msg.capture(), eq(true));
        assertThat(msg.getValue().getText()).isEqualTo("讲个笑话");
        InOrder textOrder = inOrder(aecService, messageService, persona);
        textOrder.verify(aecService).initSession(SESSION_ID);
        textOrder.verify(messageService).sendSttMessage(session, "讲个笑话");
        textOrder.verify(persona).chat(any(UserMessage.class), eq(true));
    }

    @Test
    void bargeInResolutionDistinguishesBackchannelEchoAsideAndRealInterrupt() {
        when(intentService.isBackchannel("嗯嗯")).thenReturn(true);
        assertThat(dialogueService.resolveBargeIn(session, persona, "嗯嗯")).isFalse();
        assertThat(dialogueService.resolveBargeIn(session, persona, "")).isFalse();

        when(player.recentlySpoke("等我一下哈。")).thenReturn(true);
        assertThat(dialogueService.resolveBargeIn(session, persona, "等我一下哈。")).isFalse();

        when(intentService.isBackchannel("对，他逻辑有问题")).thenReturn(false);
        when(addresseeClassifier.judge(any(), any(), any(), eq("对，他逻辑有问题"))).thenReturn(Verdict.NOT_DIRECTED);
        assertThat(dialogueService.resolveBargeIn(session, persona, "对，他逻辑有问题")).isFalse();
        verify(persona, never()).markInterrupted();

        // 问句后的肯定答复走模型判定
        when(player.spokenSentences()).thenReturn(List.of("要我现在设闹钟吗？"));
        when(addresseeClassifier.judge(any(), any(), any(), eq("好的"))).thenReturn(Verdict.DIRECTED);
        assertThat(dialogueService.resolveBargeIn(session, persona, "好的")).isTrue();
        verify(persona).markInterrupted();
        verify(persona).interrupt();
        verify(player).abort();

        ArgumentCaptor<ChatAbortedEvent> evt = ArgumentCaptor.forClass(ChatAbortedEvent.class);
        verify(eventPublisher).publishEvent(evt.capture());
        assertThat(evt.getValue().getReason()).isEqualTo(AbortReason.BARGE_IN);

        // BARGE_IN 保持 THINKING，DEVICE_ABORT 无 Persona 也停播放器并清 AEC
        session.transitionTo(DeviceState.THINKING);
        dialogueService.abortDialogue(session, AbortReason.BARGE_IN);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.THINKING);

        session.getDialogueContext().takePersona();
        dialogueService.abortDialogue(session, AbortReason.DEVICE_ABORT);
        verify(aecService, times(3)).clearReference(SESSION_ID);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.LISTENING);
    }

    @Test
    void discardedTurnsReleaseThinkingWithoutOverwritingSpeaking() throws Exception {
        CountDownLatch emptyDone = new CountDownLatch(1);
        doAnswer(inv -> {
            inv.<Flux<byte[]>>getArgument(0).blockLast(AWAIT);
            awaitNotListening();
            emptyDone.countDown();
            return SttResult.textOnly("");
        }).when(sttService).stream(any(), any(), any());
        speak();
        assertThat(emptyDone.await(3, TimeUnit.SECONDS)).isTrue();
        verify(session, timeout(3000)).transitionIf(DeviceState.THINKING, DeviceState.IDLE);
        verify(persona, never()).prepareTurn();

        // 回声释放 THINKING
        CountDownLatch echoDone = new CountDownLatch(1);
        when(player.recentlySpoke("等我一下哈。")).thenReturn(true);
        doAnswer(inv -> {
            inv.<Flux<byte[]>>getArgument(0).blockLast(AWAIT);
            awaitNotListening();
            echoDone.countDown();
            return SttResult.textOnly("等我一下哈。");
        }).when(sttService).stream(any(), any(), any());
        speak();
        assertThat(echoDone.await(3, TimeUnit.SECONDS)).isTrue();
        verify(session, timeout(3000).times(2)).transitionIf(DeviceState.THINKING, DeviceState.IDLE);

        // 正在 SPEAKING 时空结果不覆盖
        CountDownLatch speakingDone = new CountDownLatch(1);
        doAnswer(inv -> {
            inv.<Flux<byte[]>>getArgument(0).blockLast(AWAIT);
            speakingDone.countDown();
            return SttResult.textOnly("");
        }).when(sttService).stream(any(), any(), any());
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, frame()),
                        new VadResult(VadStatus.SPEECH_END, frame()));
        dialogueService.processAudioData(session, frame());
        session.transitionTo(DeviceState.SPEAKING);
        dialogueService.processAudioData(session, frame());
        assertThat(speakingDone.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.SPEAKING);
    }

    @Test
    void faultNotificationsCoverSttFailureSuccessMissingServiceAndFailedWake() {
        doAnswer(inv -> {
            inv.<Flux<byte[]>>getArgument(0).collectList().block(AWAIT);
            return SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
        }).when(sttService).stream(any(), any(), any());
        speak();
        verify(faultNotifier, timeout(3000)).onSttFailed(session);

        doAnswer(inv -> {
            inv.<Flux<byte[]>>getArgument(0).collectList().block(AWAIT);
            return SttResult.textOnly("你好");
        }).when(sttService).stream(any(), any(), any());
        speak();
        verify(faultNotifier, timeout(3000)).onSttSucceeded(session);

        when(persona.getSttService()).thenReturn(null);
        speak();
        verify(faultNotifier, timeout(3000)).onSttUnavailable(session);

        session.getDialogueContext().takePersona();
        speak();
        verify(faultNotifier, timeout(3000)).onSessionUnavailable(session);

        when(personaFactory.buildPersona(session)).thenThrow(new IllegalStateException("无模型"));
        when(faultNotifier.onSessionUnavailable(session)).thenReturn(false);
        session.transitionTo(DeviceState.SPEAKING);
        dialogueService.handleWakeWord(session, "你好小智");
        assertThat(session.getDeviceState()).isNotEqualTo(DeviceState.SPEAKING);
    }

    private void speak() {
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, frame()),
                        new VadResult(VadStatus.SPEECH_END, frame()));
        dialogueService.processAudioData(session, frame());
        dialogueService.processAudioData(session, frame());
    }

    private void awaitNotListening() {
        long deadline = System.nanoTime() + AWAIT.toNanos();
        while (System.nanoTime() < deadline && session.getDeviceState() == DeviceState.LISTENING) {
            LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
        }
    }

    private static byte[] frame() {
        byte[] p = new byte[60];
        ThreadLocalRandom.current().nextBytes(p);
        return p;
    }
}
