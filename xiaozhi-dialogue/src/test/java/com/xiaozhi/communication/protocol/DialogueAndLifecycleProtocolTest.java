package com.xiaozhi.communication.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.common.Speech;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.FakeDevice;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.FakeWebSocketTransport;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.ScriptedVadService;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.event.ChatAbortedEvent;
import com.xiaozhi.dialogue.event.TtsPlaybackCompletedEvent;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ReplyTag;
import com.xiaozhi.dialogue.playback.ScheduledPlayer;
import com.xiaozhi.dialogue.playback.Synthesizer;
import com.xiaozhi.dialogue.runtime.DialogueTurn;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.PersonaListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.xiaozhi.communication.protocol.ProtocolTestHarness.awaitUntil;
import static com.xiaozhi.communication.protocol.ProtocolTestHarness.readJson;
import static com.xiaozhi.communication.protocol.ProtocolTestHarness.stayFalse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 多轮对话边界、长句换流、退出告别、listen 状态机、goodbye/重连竞态与多设备并发无泄漏的协议不变量 */
class DialogueAndLifecycleProtocolTest {

    private static final String DEVICE_ID = "94:a9:90:2b:dd:18";
    private static final String OTHER_ID = "94:a9:90:2b:dd:19";

    private ProtocolTestHarness harness;
    private ChatModel chatModel;
    private PersonaListener personaListener;
    private Conversation conversation;
    private GatedSynthesizer synthesizer;
    private final Deque<String> scriptedReplies = new ConcurrentLinkedDeque<>();
    private final List<DialogueTurn> committedTurns = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        harness = ProtocolTestHarness.create();
        chatModel = mock(ChatModel.class);
        personaListener = mock(PersonaListener.class);
        lenient().doAnswer(i -> {
            committedTurns.add(i.getArgument(0));
            return null;
        }).when(personaListener).onDialogueTurn(any());
        lenient().when(chatModel.stream(any(Prompt.class))).thenAnswer(i ->
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(
                        scriptedReplies.isEmpty() ? "" : scriptedReplies.poll()))))));
    }

    @AfterEach
    void tearDown() {
        if (synthesizer != null) {
            synthesizer.releasePlayback();
        }
        harness.shutdown();
    }

    @Test
    @DisplayName("多轮对话保序且流隔离，空识别回 IDLE，收句后尾音不污染，长句换流合并一次回答")
    void multiTurnOrderEmptyRecognitionAndSegmentRotation() {
        installChatPersona();
        FakeDevice device = harness.connect(DEVICE_ID).hello();
        ChatSession session = device.session();

        harness.stt().withFinalText("");
        device.transport().clearOutbound();
        device.listenStart(ListenMode.AUTO);
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_END);
        awaitUntil("空识别结束回 IDLE", () -> harness.stt().completedStreams() == 1
                && session.getDeviceState() == DeviceState.IDLE);
        assertThat(device.transport().jsonSignatures()).doesNotContain("stt", "tts:start");

        List<Sinks.Many<byte[]>> sinks = new ArrayList<>();
        for (String[] turn : new String[][]{{"今天天气怎么样", "外面是晴天。"}, {"现在几点了", "刚过八点。"}}) {
            runTurn(device, turn[0], turn[1]);
            List<String> flow = outboundFlow(device);
            assertThat(flow).containsSubsequence("stt", "tts:start", "llm", "tts:sentence_start", "binary", "tts:stop");
            assertThat(flow.getLast()).isEqualTo("tts:stop");
            sinks.add(session.getAudioSinks());
        }
        assertThat(sinks).doesNotHaveDuplicates();
        assertThat(harness.events().eventsOf(TtsPlaybackCompletedEvent.class)).hasSize(2);
        assertThat(texts(conversation.rawMessages())).containsExactly("今天天气怎么样", "外面是晴天。", "现在几点了", "刚过八点。");

        int sttFramesBefore = harness.stt().receivedFrames().size();
        int vadBefore = harness.vad().processedFrames().size();
        device.sendFrames(ScriptedVadService.SPEECH_CONTINUE);
        awaitUntil("尾音过 VAD", () -> harness.vad().processedFrames().size() == vadBefore + 1);
        assertThat(harness.stt().receivedFrames()).hasSize(sttFramesBefore);

        // 长句 SPEECH_ROTATE 换流合并一次回答
        scriptedReplies.add("好，记住了。");
        harness.stt().withFinalTexts("我先说前半段，", "再说后半段。");
        device.transport().clearOutbound();
        device.listenStart(ListenMode.AUTO);
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_ROTATE,
                ScriptedVadService.SPEECH_CONTINUE, ScriptedVadService.SPEECH_END);
        device.transport().awaitJson("tts:stop");
        awaitUntil("长句本轮播完", () -> !session.getPlayer().hasContent()
                && session.getDeviceState() == DeviceState.LISTENING);
        assertThat(Collections.frequency(outboundFlow(device), "tts:start")).isEqualTo(1);
        assertThat(texts(conversation.rawMessages())).endsWith("我先说前半段，再说后半段。", "好，记住了。");
    }

    @Test
    @DisplayName("退出意图播完告别语才关会话，播放期拦截 listen")
    void exitIntentClosesSessionAfterFarewellPlayback() {
        installChatPersona();
        FakeDevice device = harness.connect(DEVICE_ID).hello();
        ChatSession session = device.session();
        device.listenStart(ListenMode.AUTO);

        synthesizer.holdPlayback();
        harness.stt().withFinalText("拜拜");
        device.transport().clearOutbound();
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_END);
        assertThat(device.transport().awaitJson("tts:sentence_start").path("text").asText())
                .isEqualTo(ProtocolTestHarness.GOODBYE_TEXT);
        assertThat(session.getDialogueContext().isInFarewell()).isTrue();
        device.listenStart(ListenMode.MANUAL);
        assertThat(session.getMode()).isEqualTo(ListenMode.AUTO);

        synthesizer.releasePlayback();
        awaitUntil("告别播完后会话关闭", () -> !device.transport().isOpen());
        assertThat(outboundFlow(device).getLast()).isEqualTo("tts:stop");
        assertThat(harness.sessionManager().getSession(session.getSessionId())).isNull();
    }

    @Test
    @DisplayName("listen 状态机：manual 收句与取消、auto/realtime 一致、detect 排空预缓冲与 text 抢断")
    void listenStateMachineCoversManualAutoDetectAndText() {
        installChatPersona();
        FakeDevice device = harness.connect(DEVICE_ID).hello();
        ChatSession session = device.session();

        for (int i = 0; i < 120; i++) {
            device.sendAudio(FakeDevice.frame(ScriptedVadService.NO_SPEECH));
        }
        scriptedReplies.add("你好呀，我在听");
        device.listenDetect("小智");
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.SPEAKING);
        assertThat(device.transport().awaitJson("tts:sentence_start").path("text").asText()).isEqualTo("你好呀，我在听");
        assertThat(session.drainWakeWordAudio()).isEmpty();

        harness.stt().hangUntilReleased().withFinalText("");
        device.listenStart(ListenMode.MANUAL);
        assertThat(harness.vad().autoSegmentOf(device.sessionId())).isFalse();
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_CONTINUE);
        Sinks.Many<byte[]> sink = session.getAudioSinks();
        device.listenStop();
        awaitUntil("松手进 THINKING", () -> session.getDeviceState() == DeviceState.THINKING);
        assertThat(session.getAudioSinks()).isSameAs(sink);
        harness.stt().release();
        awaitUntil("空终稿回 IDLE", () -> harness.stt().completedStreams() == 1 && session.getDeviceState() == DeviceState.IDLE);

        device.listenStart(ListenMode.MANUAL).listenStop();
        assertThat(session.getAudioSinks()).isNull();
        assertThat(harness.vad().isSessionInitialized(device.sessionId())).isFalse();

        device.listenStart(ListenMode.REAL_TIME);
        assertThat(harness.vad().autoSegmentOf(device.sessionId())).isTrue();

        synthesizer.holdPlayback();
        scriptedReplies.add("第一段回复");
        scriptedReplies.add("第二段回复");
        device.transport().clearOutbound();
        device.listenText("讲个故事");
        device.transport().awaitJson("tts:sentence_start");
        device.transport().clearOutbound();
        device.listenText("讲个笑话");
        synthesizer.releasePlayback();
        awaitUntil("第二段开始下发", () -> device.transport().jsonMessages().stream()
                .anyMatch(n -> "第二段回复".equals(n.path("text").asText())));
        assertThat(device.transport().jsonSignatures()).containsSubsequence("tts:stop", "stt", "tts:sentence_start");
        assertThat(harness.events().eventsOf(ChatAbortedEvent.class))
                .extracting(ChatAbortedEvent::getReason).contains(AbortReason.TEXT_INPUT);
    }

    @Test
    @DisplayName("goodbye 与重连竞态：拆资源写离线，旧连接不误写新会话离线或解绑，Persona 摘后可唤醒重建")
    void goodbyeReconnectRaceAndWakeRebuild() {
        FakeDevice first = harness.connect(DEVICE_ID).hello().listenStart(ListenMode.AUTO);
        String oldId = first.sessionId();
        awaitUntil("上线落库", () -> countState(DEVICE_ID, DeviceBO.DEVICE_STATE_ONLINE) == 1);

        first.goodbye();
        assertThat(harness.vad().autoSegmentOf(oldId)).isNull();
        assertThat(harness.aec().resetCalls()).containsExactly(oldId);
        assertThat(harness.events().eventsOf(ChatAbortedEvent.class))
                .extracting(ChatAbortedEvent::getReason).containsExactly(AbortReason.DEVICE_GOODBYE);
        verify(harness.deviceRegistry()).unbindIfOwned(DEVICE_ID);
        first.disconnect();
        awaitUntil("离线落库一次", () -> countState(DEVICE_ID, DeviceBO.DEVICE_STATE_OFFLINE) == 1);
        stayFalse("不重复写离线", Duration.ofMillis(120), () -> countState(DEVICE_ID, DeviceBO.DEVICE_STATE_OFFLINE) > 1);

        FakeDevice stale = harness.connect(OTHER_ID).hello();
        awaitUntil("旧连接上线落库", () -> countState(OTHER_ID, DeviceBO.DEVICE_STATE_ONLINE) == 1);
        FakeDevice fresh = harness.connect(OTHER_ID).hello();
        stale.disconnect();
        awaitUntil("新连接上线落库", () -> countState(OTHER_ID, DeviceBO.DEVICE_STATE_ONLINE) == 2);
        assertThat(harness.sessionManager().getSessionByDeviceId(OTHER_ID)).isSameAs(fresh.session());
        assertThat(countState(OTHER_ID, DeviceBO.DEVICE_STATE_OFFLINE)).isZero();
        verify(harness.deviceRegistry(), never()).unbindIfOwned(OTHER_ID);

        Persona detached = fresh.session().getDialogueContext().takePersona();
        assertThat(detached).isNotNull();
        fresh.listenDetect("你好小智");
        awaitUntil("唤醒重建 Persona", () -> fresh.session().getPersona() != null);
        assertThat(fresh.session().getPersona()).isNotSameAs(detached);
    }

    @Test
    @DisplayName("并发多设备完整生命周期与重连不残留会话、索引、VAD 与 AEC")
    void concurrentLifecyclesAndReconnectsLeaveNoLeaks() {
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            String id = String.format("94:a9:90:2b:dd:%02d", i);
            harness.withBoundDevice(id, 1);
            ids.add(id);
        }
        List<String> sessions = new CopyOnWriteArrayList<>();
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (String id : ids) {
                pool.execute(() -> runGuarded(start, failures, () -> {
                    for (int r = 0; r < 4; r++) {
                        FakeDevice d = harness.connect(id).hello().listenStart(ListenMode.AUTO);
                        d.sendFrames(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_END);
                        d.abort("wake_word_detected").disconnect();
                        sessions.add(d.sessionId());
                    }
                }));
            }
            for (int i = 0; i < 2; i++) {
                pool.execute(() -> runGuarded(start, failures, () -> {
                    for (int r = 0; r < 6; r++) {
                        harness.connect(ids.getFirst()).hello().disconnect();
                    }
                }));
            }
            start.countDown();
        }
        assertThat(failures).isEmpty();
        awaitUntil("会话表与设备索引已清空", () -> harness.sessionManager().getAllSessions().isEmpty()
                && harness.deviceSessionIndex().isEmpty());
        assertThat(sessions).allSatisfy(sid -> assertThat(harness.vad().isSessionInitialized(sid)).isFalse());
        assertThat(harness.aec().resetCalls()).containsAll(sessions);
    }

    private void runTurn(FakeDevice device, String userText, String reply) {
        scriptedReplies.add(reply);
        harness.stt().withFinalText(userText);
        device.transport().clearOutbound();
        device.listenStart(ListenMode.AUTO);
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_CONTINUE, ScriptedVadService.SPEECH_END);
        device.transport().awaitJson("tts:stop");
        awaitUntil("本轮播完", () -> !device.session().getPlayer().hasContent()
                && device.session().getDeviceState() == DeviceState.LISTENING);
    }

    private void installChatPersona() {
        lenient().doAnswer(i -> buildChatPersona(i.getArgument(0)))
                .when(harness.personaFactory()).buildPersona(any(ChatSession.class));
        lenient().doAnswer(i -> buildChatPersona(i.getArgument(0)))
                .when(harness.personaFactory()).buildPersona(any(ChatSession.class), any(), any());
    }

    private Persona buildChatPersona(ChatSession chatSession) {
        return chatSession.getDialogueContext().ensurePersona(() -> {
            ProtocolTestHarness.installToolsSessionHolder(chatSession);
            Player player = chatSession.getDialogueContext().ensurePlayer(
                    () -> new ScheduledPlayer(chatSession, harness.messageSender()));
            synthesizer = new GatedSynthesizer(chatSession, player);
            conversation = Conversation.of(chatSession.getDevice().getDeviceId(), 1,
                    chatSession.getSessionId(), "协议测试角色", 1);
            return Persona.builder()
                    .sessionManager(harness.sessionManager())
                    .sessionId(chatSession.getSessionId())
                    .listener(personaListener)
                    .sttService(harness.stt())
                    .chatModel(chatModel)
                    .synthesizer(synthesizer)
                    .player(player)
                    .conversation(conversation)
                    .build();
        });
    }

    private static final class GatedSynthesizer extends Synthesizer {
        private volatile Disposable disposable;
        private volatile CountDownLatch gate;

        private GatedSynthesizer(ChatSession session, Player player) {
            super(session, null, player, null);
        }

        @Override
        protected Flux<Speech> roleSentence(String text, String mood) {
            return Flux.empty();
        }

        @Override
        public void synthesize(Flux<String> flux, ReplyTag tag) {
            disposable = flux.subscribe(t -> speak(t, tag), e -> {}, () -> {});
        }

        @Override
        public void synthesize(String text) {
            speak(text, null);
        }

        @Override
        public void cancel() {
            if (disposable != null) disposable.dispose();
        }

        @Override
        public boolean isActive() {
            return disposable != null && !disposable.isDisposed();
        }

        void holdPlayback() {
            gate = new CountDownLatch(1);
        }

        void releasePlayback() {
            CountDownLatch g = gate;
            gate = null;
            if (g != null) g.countDown();
        }

        private void speak(String text, ReplyTag tag) {
            if (!StringUtils.hasText(text)) return;
            List<Speech> head = List.of(Speech.ofOpus(new byte[]{0, 1}, text));
            List<Speech> tail = List.of(Speech.ofOpus(new byte[]{1, 1}), Speech.ofOpus(new byte[]{2, 1}, "后续一句"));
            Flux<Speech> flux = Flux.fromIterable(head);
            CountDownLatch current = gate;
            if (current != null) {
                flux = flux.concatWith(Flux.defer(() -> {
                    try {
                        current.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Flux.fromIterable(tail);
                }));
            } else {
                flux = flux.concatWith(Flux.fromIterable(tail));
            }
            player.play(flux, tag);
        }
    }

    private static void runGuarded(CountDownLatch start, List<Throwable> failures, Runnable task) {
        try {
            start.await();
            task.run();
        } catch (Throwable t) {
            failures.add(t);
        }
    }

    private int countState(String deviceId, String state) {
        return (int) harness.deviceWriter().stateUpdates().stream()
                .filter(u -> deviceId.equals(u.deviceId()) && state.equals(u.state())).count();
    }

    private static List<String> outboundFlow(FakeDevice device) {
        List<String> flow = new ArrayList<>();
        for (FakeWebSocketTransport.Sent sent : device.transport().snapshot()) {
            if (sent.binary()) {
                flow.add("binary");
                continue;
            }
            JsonNode node = readJson(sent.text());
            String state = node.path("state").asText("");
            flow.add(state.isEmpty() ? node.path("type").asText("") : node.path("type").asText("") + ":" + state);
        }
        return flow;
    }

    private static List<String> texts(List<Message> messages) {
        return messages.stream().map(Message::getText).toList();
    }
}
