package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.service.ModelTimeoutPolicy;
import com.xiaozhi.ai.tool.ToolCallActivityRegistry;
import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.playback.PlaybackResult;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ReplyTag;
import com.xiaozhi.dialogue.playback.Synthesizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Persona 生命周期不变量：非空对话契约、元标签清洗、失败兜底、超时与工具顺延、告别关会话与附和/告别/超时话术规则 */
@ExtendWith(MockitoExtension.class)
class PersonaLifecycleTest {

    private static final Duration TIMEOUT_WINDOW = Duration.ofMillis(200);

    @Mock
    private SessionManager sessionManager;
    @Mock
    private PersonaListener listener;
    @Mock
    private ChatModel chatModel;
    @Mock
    private ToolsSessionHolder toolsSessionHolder;
    @Mock
    private MessageSender messageSender;
    @Mock
    private FaultNotifier faultNotifier;
    @Mock
    private WebSocketSession springSession;

    private final ToolCallActivityRegistry activity = new ToolCallActivityRegistry();
    private WebSocketChatSession session;

    @BeforeEach
    void setUp() {
        lenient().when(springSession.getId()).thenReturn("s1");
        lenient().when(springSession.isOpen()).thenReturn(true);
        session = new WebSocketChatSession(springSession);
        session.getDialogueContext().ensureToolsSessionHolder(() -> toolsSessionHolder);
        lenient().when(toolsSessionHolder.getAllFunction()).thenReturn(List.of());
        lenient().when(sessionManager.getSession("s1")).thenReturn(session);
        lenient().when(faultNotifier.replyFailed(session)).thenReturn(Optional.of("抱歉，我刚刚走神了"));
    }

    @Test
    void conversationContractAndMetaTagStrippingWork() {
        assertThatThrownBy(() -> Persona.builder().sessionId("s1").build())
                .isInstanceOf(NullPointerException.class).hasMessageContaining("conversation");

        Conversation conv = Conversation.of("dev-1", 1, "s1", "角色", 1);
        Persona persona = Persona.builder().sessionId("s1").conversation(conv).build();
        conv.add(new UserMessage("第一句"));
        List<Message> snapshot = persona.conversationMessages();
        conv.add(new UserMessage("第二句"));
        assertThat(snapshot).extracting(Message::getText).containsExactly("第一句");
        assertThat(persona.conversationMessages()).extracting(Message::getText).containsExactly("第一句", "第二句");

        AssistantMessage.ToolCall call = new AssistantMessage.ToolCall("id1", "function", "get_weather", "{}");
        AssistantMessage tagged = AssistantMessage.builder()
                .content("[happy] 我查一下").properties(Map.of("k", "v")).toolCalls(List.of(call)).build();
        AssistantMessage cleaned = Persona.stripMetaTags(tagged);
        assertThat(cleaned.getText()).isEqualTo("我查一下");
        assertThat(cleaned.getMetadata()).containsEntry("k", "v");
        assertThat(cleaned.getToolCalls()).containsExactly(call);

        AssistantMessage plain = new AssistantMessage("今天天气不错");
        assertThat(Persona.stripMetaTags(plain)).isSameAs(plain);
    }

    @Test
    void errorFallbackAndFarewellLifecycleWork() {
        Synthesizer mockSynth = mock(Synthesizer.class);
        Player mockPlayer = mock(Player.class);
        Persona persona = Persona.builder()
                .sessionManager(sessionManager).sessionId("s1")
                .synthesizer(mockSynth).player(mockPlayer)
                .conversation(Conversation.of("dev", 1, "s1", "role", 1))
                .faultNotifier(faultNotifier).build();
        session.getDialogueContext().ensurePersona(() -> persona);
        session.getDialogueContext().ensurePlayer(() -> mockPlayer);

        assertThat(persona.withErrorFallback(Flux.error(new IllegalStateException("挂了"))).collectList().block()).isEmpty();
        verify(mockSynth).synthesize("抱歉，我刚刚走神了");

        assertThat(persona.withErrorFallback(Flux.just("前半句").concatWith(Flux.error(new IllegalStateException("断了"))))
                .collectList().block()).containsExactly("前半句");
        verify(mockSynth, times(1)).synthesize(anyString());

        persona.withErrorFallback(Flux.just("", "  ").concatWith(Flux.error(new IllegalStateException("空")))).collectList().block();
        verify(mockSynth, times(2)).synthesize("抱歉，我刚刚走神了");

        // 告别与取消告别
        persona.sendFarewell("好的，拜拜~");
        ArgumentCaptor<Runnable> after = ArgumentCaptor.forClass(Runnable.class);
        verify(mockPlayer).setFunctionAfterChat(after.capture());
        assertThat(session.getDialogueContext().isInFarewell()).isTrue();
        after.getValue().run();
        verify(sessionManager).closeSession(session);

        persona.sendFarewell("先退下啦~");
        session.getDialogueContext().cancelFarewell();
        verify(mockPlayer, times(2)).setFunctionAfterChat(after.capture());
        after.getValue().run();
        verify(sessionManager, times(1)).closeSession(any(ChatSession.class));

        when(springSession.isOpen()).thenReturn(false);
        persona.sendFarewell("关通道不说");
        verify(mockSynth, never()).synthesize("关通道不说");

        persona.endAfterReply();
        assertThat(session.getDialogueContext().isInFarewell()).isTrue();
    }

    @Test
    void llmTimeoutsTriggerFallbackAndRespectToolExecution() throws InterruptedException {
        // 1. 首字超时走兜底
        RecordingSynthesizer s1 = new RecordingSynthesizer(session);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.never());
        personaWith(s1).chat(new UserMessage("讲个故事"), false);
        assertThat(s1.finished.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(s1.texts).containsExactly("抱歉，我刚刚走神了");
        verify(listener, timeout(1000)).onError(any(), isA(TimeoutException.class));

        // 2. 半途停吐直接收尾不道歉
        RecordingSynthesizer s2 = new RecordingSynthesizer(session);
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.concat(Flux.just(reply("从前有座山。")), Flux.never()));
        personaWith(s2).chat(new UserMessage("讲个故事"), false);
        assertThat(s2.finished.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(String.join("", s2.texts)).isEqualTo("从前有座山。");

        // 3. 工具执行期间不算沉默，执行完后照常出字
        RecordingSynthesizer s3 = new RecordingSynthesizer(session);
        when(chatModel.stream(any(Prompt.class))).thenAnswer(inv -> {
            Prompt prompt = inv.getArgument(0);
            String key = ToolCallActivityRegistry.keyOf(((ToolCallingChatOptions) prompt.getOptions()).getToolContext());
            return Mono.fromRunnable(() -> activity.begin(key))
                    .then(Mono.delay(TIMEOUT_WINDOW.multipliedBy(2)))
                    .doOnNext(t -> activity.end(key))
                    .thenMany(Flux.just(reply("查好了。")));
        });
        personaWith(s3).chat(new UserMessage("帮我查一下"), false);
        assertThat(s3.finished.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(String.join("", s3.texts)).isEqualTo("查好了。");
    }

    @Test
    void startNewTopicDefersClearUntilCommitIgnoresStaleTurnAndEndsConversation() {
        Conversation conv = Conversation.of("dev", 1, "s1", "role", 1);
        RecordingSynthesizer synth = new RecordingSynthesizer(session);
        Persona persona = Persona.builder()
                .sessionManager(sessionManager).sessionId("s1").listener(listener)
                .chatModel(chatModel).synthesizer(synth).player(synth.silentPlayer)
                .conversation(conv).build();
        session.getDialogueContext().ensurePersona(() -> persona);

        // 生成途中开新话题：此刻不清，等本轮落库后再清空内存历史
        Sinks.Many<ChatResponse> firstLlm = Sinks.many().unicast().onBackpressureBuffer();
        when(chatModel.stream(any(Prompt.class))).thenReturn(firstLlm.asFlux());
        UserMessage user = new UserMessage("换个话题吧");
        persona.chat(user, false);
        persona.startNewTopic(null);
        assertThat(conv.rawMessages()).extracting(Message::getText).containsExactly("换个话题吧");

        firstLlm.tryEmitNext(reply("好的，聊点别的"));
        firstLlm.tryEmitComplete();
        assertThat(conv.rawMessages()).isEmpty();
        ArgumentCaptor<DialogueTurn> turnCaptor = ArgumentCaptor.forClass(DialogueTurn.class);
        verify(listener).onDialogueTurn(turnCaptor.capture());
        assertThat(turnCaptor.getValue().getUserMessage()).isSameAs(user);
        assertThat(turnCaptor.getValue().getAssistantMessage().getText()).isEqualTo("好的，聊点别的");

        // 过期轮次号不触发清空；本轮收尾后再开新话题立即清空
        Sinks.Many<ChatResponse> secondLlm = Sinks.many().unicast().onBackpressureBuffer();
        when(chatModel.stream(any(Prompt.class))).thenReturn(secondLlm.asFlux());
        persona.chat(new UserMessage("讲个笑话"), false);
        persona.startNewTopic(-1L);
        secondLlm.tryEmitNext(reply("从前有个人"));
        secondLlm.tryEmitComplete();
        assertThat(conv.rawMessages()).extracting(Message::getText).containsExactly("讲个笑话", "从前有个人");

        persona.startNewTopic(null);
        assertThat(conv.rawMessages()).isEmpty();

        // 结束对话触发剩余轮次刷入摘要
        Conversation mockConv = mock(Conversation.class);
        Persona ending = Persona.builder().sessionId("s1").conversation(mockConv).build();
        ending.endConversation();
        verify(mockConv).flush();
    }

    @Test
    void goodbyeAndTimeoutSuppliersDoNotOverlap() {
        List<String> openings = List.of("好的", "好哒", "好嘞", "收到", "明白", "行");
        assertThat(GoodbyeMessageSupplier.GOODBYE_MESSAGES).isNotEmpty()
                .allSatisfy(m -> assertThat(openings).anyMatch(m::startsWith));
        assertThat(new GoodbyeMessageSupplier().get()).isIn(GoodbyeMessageSupplier.GOODBYE_MESSAGES);

        assertThat(TimeoutMessageSupplier.TIMEOUT_MESSAGES).isNotEmpty()
                .doesNotContainAnyElementsOf(GoodbyeMessageSupplier.GOODBYE_MESSAGES)
                .allSatisfy(m -> {
                    assertThat(m).isNotBlank();
                    assertThat(openings).noneMatch(m::startsWith);
                });
        assertThat(new TimeoutMessageSupplier().get()).isIn(TimeoutMessageSupplier.TIMEOUT_MESSAGES);
    }

    @ParameterizedTest
    @ValueSource(strings = {"嗯", "嗯嗯", "对的。", "好的", "OK", "继续", "然后呢？", "队", ""})
    void backchannelKeepsPlaying(String text) {
        assertThat(new BackchannelDetector().isBackchannel(text)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"停下", "等等", "换一个", "拜拜", "好了", "知道了", "今天天气怎么样", "no"})
    void realSpeechInterrupts(String text) {
        assertThat(new BackchannelDetector().isBackchannel(text)).isFalse();
    }

    private Persona personaWith(RecordingSynthesizer synth) {
        return Persona.builder()
                .sessionManager(sessionManager).sessionId("s1").listener(listener)
                .chatModel(chatModel).synthesizer(synth).player(synth.silentPlayer)
                .conversation(Conversation.of("dev", 1, "s1", "role", 1))
                .modelTimeouts(new ModelTimeoutPolicy(TIMEOUT_WINDOW, TIMEOUT_WINDOW, activity))
                .faultNotifier(faultNotifier).build();
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private final class RecordingSynthesizer extends Synthesizer {
        final List<String> texts = new CopyOnWriteArrayList<>();
        final CountDownLatch finished = new CountDownLatch(1);
        final Player silentPlayer;

        RecordingSynthesizer(WebSocketChatSession s) {
            this(s, new Player(s, messageSender) {
                @Override
                public CompletableFuture<PlaybackResult> play(Flux<Speech> speechFlux, ReplyTag tag) {
                    return CompletableFuture.completedFuture(PlaybackResult.COMPLETED);
                }
            });
        }

        private RecordingSynthesizer(WebSocketChatSession s, Player p) {
            super(s, null, p, null);
            this.silentPlayer = p;
        }

        @Override protected Flux<Speech> roleSentence(String text, String mood) { return Flux.empty(); }
        @Override public void synthesize(Flux<String> flux, ReplyTag tag) { flux.subscribe(texts::add, e -> finished.countDown(), finished::countDown); }
        @Override public void synthesize(String text) { texts.add(text); }
        @Override public void cancel() {}
        @Override public boolean isActive() { return finished.getCount() > 0; }
    }
}
