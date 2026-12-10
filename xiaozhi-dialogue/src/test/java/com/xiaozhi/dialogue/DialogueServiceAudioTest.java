package com.xiaozhi.dialogue;

import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.SerialTaskRegistry;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.audio.VadService.VadResult;
import com.xiaozhi.dialogue.audio.VadService.VadStatus;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.IntentService;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.SpeechTurn;
import com.xiaozhi.dialogue.runtime.UserSpeechAudio;
import com.xiaozhi.storage.service.StorageService;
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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DialogueService 音频门禁、收句终结、长句换流、STT 重放与用户音频异步上传不变量 */
@ExtendWith(MockitoExtension.class)
class DialogueServiceAudioTest {

    private static final String SESSION_ID = "audio-session";
    private static final Duration AWAIT = Duration.ofSeconds(3);
    private static final byte FIRST_SEG = 1;
    private static final byte SECOND_SEG = 2;
    private static final byte REPLAY_SEG = 9;

    @TempDir
    Path tempDir;

    @Mock
    private VadService vadService;
    @Mock
    private SessionManager sessionManager;
    @Mock
    private IntentService intentService;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private StorageServiceFactory storageServiceFactory;
    @Mock
    private StorageService storageService;
    @Mock
    private FaultNotifier faultNotifier;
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
        session.setDevice(boundDevice());
        session.setMode(ListenMode.AUTO);
        session.getDialogueContext().ensurePersona(() -> persona);
        session.getDialogueContext().ensurePlayer(() -> player);
        lenient().when(personaFactory.buildPersona(session)).thenAnswer(i -> session.getPersona());
        lenient().when(persona.getSttService()).thenReturn(sttService);
        lenient().when(persona.getPlayer()).thenReturn(player);
        lenient().when(sttService.getProviderName()).thenReturn("fake-stt");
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
    void audioGateWakeCaptureAndCompleteSegmentWork() {
        // 告别期与未绑定设备丢弃音频
        session.getDialogueContext().beginFarewell();
        dialogueService.processAudioData(session, frame((byte) 1));
        session.getDialogueContext().cancelFarewell();
        session.setDevice(null);
        dialogueService.processAudioData(session, frame((byte) 2));
        verify(vadService, never()).processAudio(any(), any(), anyLong());
        assertThat(session.drainWakeWordAudio()).isEmpty();

        // VAD 未初始化进唤醒词缓冲
        session.setDevice(boundDevice());
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong())).thenReturn(null);
        byte[] wake = frame((byte) 7);
        dialogueService.processAudioData(session, wake);
        assertThat(session.drainWakeWordAudio()).containsExactly(wake);

        // SPEECH_CONTINUE 按音频流是否打开送帧，不因状态翻成 SPEAKING 误丢
        byte[] processed = {9, 8, 7};
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_CONTINUE, processed));
        session.createAudioStream();
        List<byte[]> received = new ArrayList<>();
        session.getAudioSinks().asFlux().subscribe(received::add);
        session.transitionTo(DeviceState.SPEAKING);
        dialogueService.processAudioData(session, frame((byte) 3));
        assertThat(received).containsExactly(processed);

        // completeSpeechSegment 无条件终结流；SPEAKING 保持，LISTENING 切 THINKING
        AtomicBoolean completedSpeaking = new AtomicBoolean();
        session.createAudioStream();
        session.getAudioSinks().asFlux().subscribe(d -> {}, e -> {}, () -> completedSpeaking.set(true));
        session.transitionTo(DeviceState.SPEAKING);
        dialogueService.completeSpeechSegment(session);
        assertThat(completedSpeaking).isTrue();
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.SPEAKING);

        AtomicBoolean completedListening = new AtomicBoolean();
        session.createAudioStream();
        session.getAudioSinks().asFlux().subscribe(d -> {}, e -> {}, () -> completedListening.set(true));
        SpeechTurn turn = new SpeechTurn();
        SpeechTurn.Segment seg = turn.newSegment(session.getAudioSinks());
        session.getDialogueContext().setSpeechTurn(turn);
        List<byte[]> spokenPcm = List.of(frame((byte) 5));
        when(vadService.getPcmData(SESSION_ID)).thenReturn(spokenPcm);
        session.transitionTo(DeviceState.LISTENING);
        dialogueService.completeSpeechSegment(session);
        assertThat(completedListening).isTrue();
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.THINKING);
        assertThat(seg.hasPcm()).isTrue();
        assertThat(seg.pcm()).containsExactlyElementsOf(spokenPcm);
        assertThat(turn.collectPcm(() -> List.of(frame((byte) 9)))).containsExactlyElementsOf(spokenPcm);

        // 异常路径恢复暂停的播放器；唤醒排空缓冲
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, new byte[]{1, 1}));
        when(sttService.stream(any(), any(), any())).thenThrow(new IllegalStateException("识别断开"));
        when(player.isPaused()).thenReturn(true);
        dialogueService.processAudioData(session, frame((byte) 4));
        verify(player, timeout(2000)).resume();

        session.addWakeWordAudio(new byte[]{1, 2});
        dialogueService.handleWakeWord(session, "你好小智");
        assertThat(session.drainWakeWordAudio()).isEmpty();
        verify(persona).chat("你好小智", false);
    }

    @Test
    void sttFailureReplaysWholeSentenceWhileTimeoutAndEmptyBufferSkipRetry() {
        List<byte[]> sentence = List.of(frame((byte) 1), frame((byte) 2));
        when(vadService.getPcmData(SESSION_ID)).thenReturn(sentence);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<List<byte[]>> replayed = new AtomicReference<>();
        doAnswer(inv -> {
            Flux<byte[]> audio = inv.getArgument(0);
            if (calls.incrementAndGet() == 1) {
                audio.blockLast(AWAIT);
                return SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
            }
            replayed.set(audio.collectList().block(AWAIT));
            return SttResult.textOnly("重试成功");
        }).when(sttService).stream(any(), any(), any());
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, frame((byte) 1)),
                        new VadResult(VadStatus.SPEECH_END, frame((byte) 2)));

        dialogueService.processAudioData(session, frame((byte) 1));
        dialogueService.processAudioData(session, frame((byte) 2));

        verify(persona, timeout(3000)).chat(any(), eq(true), anyLong(), any());
        assertThat(calls).hasValue(2);
        assertThat(replayed.get()).containsExactlyElementsOf(sentence);
        verify(player).sendStt("重试成功");

        // 超时不重放
        calls.set(0);
        doAnswer(inv -> {
            calls.incrementAndGet();
            inv.<Flux<byte[]>>getArgument(0).blockLast(AWAIT);
            return SttResult.failure(SttResult.FAILURE_TIMEOUT);
        }).when(sttService).stream(any(), any(), any());
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, frame((byte) 1)),
                        new VadResult(VadStatus.SPEECH_END, frame((byte) 2)));
        dialogueService.processAudioData(session, frame((byte) 1));
        dialogueService.processAudioData(session, frame((byte) 2));

        verify(faultNotifier, timeout(3000)).onSttFailed(session);
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);
        assertThat(calls).hasValue(1);
    }

    @Test
    void rotatedSegmentsMergeAndReplayFailedSegmentPcm() throws Exception {
        List<byte[]> seg1Pcm = List.of(frame(REPLAY_SEG), frame(REPLAY_SEG));
        when(vadService.getPcmData(SESSION_ID)).thenReturn(List.of(frame((byte) 0)));
        AtomicInteger calls = new AtomicInteger();
        List<List<byte[]>> received = new CopyOnWriteArrayList<>();
        CountDownLatch subscribed = new CountDownLatch(1);
        List<Thread> consumers = new CopyOnWriteArrayList<>();
        Map<Byte, SttResult> script = Map.of(
                FIRST_SEG, SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR),
                REPLAY_SEG, SttResult.textOnly("前半段，"),
                SECOND_SEG, SttResult.textOnly("后半段。"));
        when(sttService.stream(any(), any(), any())).thenAnswer(inv -> {
            calls.incrementAndGet();
            List<byte[]> frames = inv.<Flux<byte[]>>getArgument(0)
                    .doOnSubscribe(s -> subscribed.countDown())
                    .doOnNext(f -> consumers.add(Thread.currentThread()))
                    .collectList().block(AWAIT);
            received.add(frames);
            byte marker = frames != null && !frames.isEmpty() ? frames.getFirst()[0] : 0;
            return script.getOrDefault(marker, SttResult.textOnly(""));
        });
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadResult(VadStatus.SPEECH_START, frame(FIRST_SEG)),
                        new VadResult(VadStatus.SPEECH_CONTINUE, frame(FIRST_SEG)),
                        new VadResult(VadStatus.SPEECH_ROTATE, frame(SECOND_SEG), seg1Pcm),
                        new VadResult(VadStatus.SPEECH_END, frame(SECOND_SEG)));

        dialogueService.processAudioData(session, frame((byte) 0));
        assertThat(subscribed.await(AWAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
        dialogueService.processAudioData(session, frame((byte) 0));
        dialogueService.processAudioData(session, frame((byte) 0));
        dialogueService.processAudioData(session, frame((byte) 0));

        ArgumentCaptor<UserMessage> msg = ArgumentCaptor.forClass(UserMessage.class);
        verify(persona, timeout(3000).times(1)).chat(msg.capture(), eq(true), anyLong(), any());
        assertThat(calls).hasValue(3);
        assertThat(consumers).isNotEmpty().doesNotContain(Thread.currentThread());
        assertThat(msg.getValue().getText()).isEqualTo("前半段，后半段。");
        InOrder order = inOrder(player);
        order.verify(player).sendStt("前半段，");
        order.verify(player).sendStt("前半段，后半段。");
        assertThat(received.stream().filter(f -> !f.isEmpty() && f.getFirst()[0] == REPLAY_SEG).findFirst().orElseThrow())
                .containsExactlyElementsOf(seg1Pcm);
    }

    @Test
    void userAudioUploadsAsyncKeepsLocalFallbackAndSerializesWithPersistence() throws Exception {
        String key = "audio/user.wav";
        List<byte[]> pcm = List.of(new byte[3200]);
        when(storageServiceFactory.getStorageService()).thenReturn(storageService);
        when(storageService.upload(any(Path.class), anyString()))
                .thenReturn("https://oss.example.com/" + key)
                .thenThrow(new IOException("对象存储不可用"));

        UserSpeechAudio uploaded = new UserSpeechAudio(key);
        dialogueService.saveUserAudio(session, uploaded, pcm);
        assertThat(uploaded.awaitStoredPath(AWAIT)).isEqualTo("https://oss.example.com/" + key);
        assertThat(Files.exists(tempDir.resolve(key))).isTrue();
        assertThat(uploaded.duration()).isCloseTo(0.1, within(1e-6));

        CompletableFuture<String> persisted = new CompletableFuture<>();
        SerialTaskRegistry.submit(SESSION_ID, () -> persisted.complete(uploaded.storedPath()));
        assertThat(persisted.get(3, TimeUnit.SECONDS)).isEqualTo("https://oss.example.com/" + key);

        UserSpeechAudio fallback = new UserSpeechAudio("audio/fallback.wav");
        dialogueService.saveUserAudio(session, fallback, pcm);
        assertThat(fallback.awaitStoredPath(AWAIT)).isEqualTo("audio/fallback.wav");

        UserSpeechAudio empty = new UserSpeechAudio("audio/empty.wav");
        dialogueService.saveUserAudio(session, empty, List.of());
        assertThat(empty.awaitStoredPath(AWAIT)).isNull();
        verify(storageService, times(2)).upload(any(Path.class), anyString());
    }

    private static byte[] frame(byte marker) {
        byte[] payload = new byte[60];
        ThreadLocalRandom.current().nextBytes(payload);
        payload[0] = marker;
        return payload;
    }

    private static DeviceBO boundDevice() {
        DeviceBO d = new DeviceBO();
        d.setDeviceId("94:a9:90:2b:dd:18");
        d.setRoleId(1);
        d.setUserId(1);
        return d;
    }
}
