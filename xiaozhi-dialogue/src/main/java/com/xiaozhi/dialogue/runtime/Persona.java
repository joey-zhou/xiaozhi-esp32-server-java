package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.common.model.ChatToken;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.ai.llm.memory.ChatMemory;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.memory.ConversationContext;
import com.xiaozhi.ai.llm.memory.MessageTimeMetadata;
import com.xiaozhi.ai.llm.service.TextChatService;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ReplyTag;
import com.xiaozhi.dialogue.playback.Synthesizer;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.tts.SpeechTokenFilter;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.ai.tts.SpeechText;
import lombok.Builder;
import lombok.NonNull;
import lombok.Getter;
import lombok.Setter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import com.xiaozhi.ai.llm.service.ModelTimeoutPolicy;
import com.xiaozhi.ai.tool.ToolCallActivityRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import lombok.extern.slf4j.Slf4j;
/**
 * 单个角色在一条会话上的运行时主体：编排对话模型、合成与播放收尾，
 * 并由 {@link PersonaListener} 将每轮结果回调给持久化层。
 */
@Slf4j
@Builder(toBuilder = true)
public class Persona {


    private final SessionManager sessionManager;
    
    @Setter
    private String sessionId;

    private PersonaListener listener;

    @Getter
    private SttService sttService;

    /** 角色配置的语音识别热词，解析好一次，每轮识别直接用 */
    @Getter
    private List<Hotword> sttHotwords;

    /**
     * 与LLM Provider通信的具体实现类
     */
    @Getter
    private ChatModel chatModel;

    @Getter
    private Synthesizer synthesizer;

    @Getter
    private Player player;

    /**
     * 一个Session在某个时刻，只有一个活跃的Conversation。
     * 当切换角色时，Conversation应该释放新建。切换角色一般是不频繁的。
     * 构造时必须给，漏给在 build 处就抛，调用方不必判空。
     */
    @Getter
    @NonNull
    private Conversation conversation;


    /** 模型首字与静默超时，超时走失败收尾与兜底话术；为 null 时不计时 */
    private ModelTimeoutPolicy modelTimeouts;

    /** 模型失败时向它要一句提示，为空时不补 */
    private FaultNotifier faultNotifier;

    /** 当前轮次运行态，打断收尾与播完判定都从这里取 */
    @Builder.Default
    private final AtomicReference<Turn> currentTurn = new AtomicReference<>();

    /** 打断代次：每次打断递增，用于识别"STT 出结果后、chat 接管前"被打断的轮次 */
    @Builder.Default
    private final AtomicLong interruptEpoch = new AtomicLong();

    /** STT 已出结果、chat 尚未接管的轮次数，期间也算活跃 */
    @Builder.Default
    private final AtomicInteger pendingTurns = new AtomicInteger();

    /** 打断触发那一刻的当前轮次与已听到的文本，异步收尾时以它为准 */
    @Builder.Default
    private final AtomicReference<InterruptTarget> interruptTarget = new AtomicReference<>();

    private record InterruptTarget(Turn turn, String spokenText) {}

    // PersonaListener 回调实现了核心与辅助的分离：Persona 只通知"发生了什么"，持久化和监控由外部实现。

    /**
     * 获取ChatSession
     */
    private ChatSession getSession() {
        return sessionManager.getSession(sessionId);
    }

    /**
     * 一轮对话在内存里的运行态，从 chat 入口建立，到完成回调、播完、出错或打断收尾。
     */
    private static final class Turn {
        private final long turnId;
        private final UserMessage userMessage;
        private final Instant startedAt;
        /** 引出本轮的那次说话：录音落盘结果从它读；文字输入为 null */
        private final SpeechTurn speech;
        /** 首 token 时刻，也是助手消息的创建时间 */
        private final AtomicReference<Instant> ttft = new AtomicReference<>(null);
        private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.PREPARING);
        /** 完成回调落库的那一轮，播放途中被打断时据此截断 */
        private volatile DialogueTurn completedTurn;
        /** 用户要开新话题：本轮落库后清空内存历史。在本轮的锁里读写 */
        private boolean newTopic;

        private Turn(long turnId, UserMessage userMessage, Instant startedAt, SpeechTurn speech) {
            this.turnId = turnId;
            this.userMessage = userMessage;
            this.startedAt = startedAt;
            this.speech = speech;
        }
    }

    /** 本轮回复的录音标签：消息创建时刻取首 token 时刻，播完或被打断就收尾 */
    private final class TurnReplyTag implements ReplyTag {
        private final Turn turn;

        private TurnReplyTag(Turn turn) {
            this.turn = turn;
        }

        @Override
        public Instant assistantMessageCreatedAt() {
            return turn.ttft.get();
        }

        @Override
        public boolean finished() {
            Phase phase = turn.phase.get();
            return phase == Phase.CLOSED || phase == Phase.INTERRUPTED
                    || (phase == Phase.COMPLETED && !synthesizerActive());
        }

        @Override
        public String ownerId() {
            return conversation.getOwnerId();
        }

        @Override
        public Integer roleId() {
            return conversation.getRoleId();
        }

        @Override
        public String serialKey() {
            return conversation.getSessionId();
        }
    }

    /**
     * PREPARING：已进 chat，尚未开始生成；GENERATING：LLM 出 token 中；
     * COMPLETED：LLM 完成并已落库，但可能还在播；CLOSED：完整播出或出错收尾，之后的打断与本轮无关；
     * INTERRUPTED：被打断并已收尾
     */
    private enum Phase { PREPARING, GENERATING, COMPLETED, CLOSED, INTERRUPTED }

    /**
     * 处理用户查询（流式方式）。在 synthesize 订阅时才执行，准备期间被打断则不再调 LLM。
     * @param useFunctionCall 是否使用函数调用
     */
    private Flux<ChatResponse> chatStream(Turn turn, boolean useFunctionCall) {
        try {
            // 从 ToolsSessionHolder 获取实时工具列表（包含后注册的设备 MCP 工具）
            List<ToolCallback> liveTools = getSession().getToolsSessionHolder().getAllFunction();

            List<ToolCallback> effectiveTools = useFunctionCall ? liveTools : new ArrayList<>();

            ChatOptions chatOptions = ToolCallingChatOptions.builder()
                    .toolCallbacks(effectiveTools)
                    .toolContext(ToolSession.CONTEXT_SESSION_ID, sessionId)
                    .toolContext(ToolSession.CONTEXT_OWNER_ID, conversation.getOwnerId())
                    .toolContext(ToolSession.CONTEXT_TURN_ID, turn.turnId)
                    .build();

            // 准备期间被打断：用户消息已由打断收尾记入历史，这里不再生成
            if (!turn.phase.compareAndSet(Phase.PREPARING, Phase.GENERATING)) {
                return Flux.empty();
            }

            // 构建运行时上下文
            ChatSession currentSession = getSession();
            String location = currentSession.getDevice() != null ? currentSession.getDevice().getLocation() : null;
            ConversationContext ctx = new ConversationContext(location);
            List<Message> messages = conversation.messages(ctx);
            Prompt prompt = new Prompt(messages, chatOptions);

            // 连接层的读超时管不到「响应头已到、正文半途停吐」，只能在流上对两次输出之间计时；
            // 超时照常走下面的失败收尾与兜底话术，否则上游卡住时设备永远停在「思考中」
            Flux<ChatResponse> chatFlux = chatModel.stream(prompt);
            if (modelTimeouts != null) {
                chatFlux = modelTimeouts.guard(chatFlux, ToolCallActivityRegistry.key(conversation.getOwnerId(), turn.turnId));
            }
            chatFlux = chatFlux
                .doOnError(error -> {
                    listener.onError(conversation, error);
                    failTurn(turn);
                });
            // 首 token 时刻即助手消息创建时间；录音器开文件时经本轮的 ReplyTag 取它
            chatFlux = chatFlux.doOnNext(chatResponse -> turn.ttft.compareAndSet(null, DateUtils.instant()));
            return new MessageAggregator().aggregate(chatFlux, chatResponse -> completeTurn(turn, chatResponse));
        } catch (Exception e) {
            // 取工具表、记忆装配都在订阅时同步跑，抛到这里等于本轮只剩内存里的用户消息，
            // 必须自己收尾，否则聊天记录里这一轮彻底消失
            listener.onError(conversation, e);
            // 准备期就失败时先把阶段推到生成中，failTurn 的 CAS 才生效
            turn.phase.compareAndSet(Phase.PREPARING, Phase.GENERATING);
            failTurn(turn);
            return Flux.error(e);
        }
    }

    /**
     * LLM 正常完成：落库并写入历史。与打断收尾互斥，谁先切走阶段谁负责。
     */
    private void completeTurn(Turn turn, ChatResponse chatResponse) {
        synchronized (turn) {
            if (!turn.phase.compareAndSet(Phase.GENERATING, Phase.COMPLETED)) {
                return;
            }
            DialogueContext.ToolCallSnapshot snapshot = getSession().getDialogueContext().snapshotToolCalls(turn.turnId);
            if (snapshot == null) {
                return;
            }
            AssistantMessage assistant = stripMetaTags(chatResponse.getResult().getOutput());
            Usage usage = chatResponse.getMetadata() != null ? chatResponse.getMetadata().getUsage() : null;
            if (usage != null) {
                // 与落库的是同一份用量，对话据此判断上下文是否超限
                assistant.getMetadata().put(ChatMemory.USAGE_KEY, usage);
            }
            DialogueTurn dialogueTurn = buildTurn(turn, assistant, usage, snapshot, false);
            commitTurn(turn, dialogueTurn, snapshot.chains());
            turn.completedTurn = dialogueTurn;
        }
    }

    /**
     * 方括号元数据标签不进历史
     */
    static AssistantMessage stripMetaTags(AssistantMessage message) {
        String text = message.getText();
        if (text == null) {
            return message;
        }
        String cleaned = SpeechText.stripMetaTags(text);
        if (cleaned.equals(text)) {
            return message;
        }
        return AssistantMessage.builder()
                .content(cleaned)
                .properties(message.getMetadata())
                .toolCalls(message.getToolCalls())
                .media(message.getMedia())
                .build();
    }

    /**
     * LLM 出错：轮次到此为止，只记用户消息。之后兜底口播被打断也与本轮无关。
     */
    private void failTurn(Turn turn) {
        synchronized (turn) {
            if (!turn.phase.compareAndSet(Phase.GENERATING, Phase.CLOSED)) {
                return;
            }
            DialogueContext.ToolCallSnapshot snapshot = getSession().getDialogueContext().snapshotToolCalls(turn.turnId);
            DialogueTurn dialogueTurn = buildTurn(turn, null, null, snapshot, false);
            commitTurn(turn, dialogueTurn, snapshot != null ? snapshot.chains() : List.of());
        }
    }

    private DialogueTurn buildTurn(Turn turn, AssistantMessage assistant, Usage usage,
                                   DialogueContext.ToolCallSnapshot snapshot, boolean interrupted) {
        // 本轮模型真实调用的工具链，顺序即持久化顺序
        List<ToolChainPair> allChains = new ArrayList<>();
        if (snapshot != null) {
            allChains.addAll(snapshot.chains());
        }
        Instant assistantCreatedAt = null;
        if (assistant != null) {
            assistantCreatedAt = turn.ttft.get() != null ? turn.ttft.get() : DateUtils.instant();
        }
        return DialogueTurn.builder()
                .userMessage(turn.userMessage)
                .assistantMessage(assistant)
                .usage(usage)
                .conversation(conversation)
                .userMessageCreatedAt(turn.startedAt)
                .userSpeechAudio(turn.speech != null ? turn.speech.audio() : null)
                .assistantMessageCreatedAt(assistantCreatedAt)
                .toolCallDetails(snapshot != null ? snapshot.details() : List.of())
                .toolChains(allChains)
                .interrupted(interrupted)
                .build();
    }

    /**
     * 落库并写入内存历史：先模型工具链后助手消息，与持久化顺序一致。
     */
    private void commitTurn(Turn turn, DialogueTurn dialogueTurn, List<ToolChainPair> modelChains) {
        // UserMessage 的时间戳应在 DialogueTurn 中注入，与 Conversation 持有的是同一个 UserMessage。
        dialogueTurn.injectInstants();
        listener.onDialogueTurn(dialogueTurn);
        // 新一轮已开始就不清，免得把新一轮的用户消息一起清掉
        if (turn.newTopic && currentTurn.get() == turn) {
            conversation.clear();
            return;
        }
        List<Message> tail = new ArrayList<>();
        for (ToolChainPair chain : modelChains) {
            // 真实工具链没有独立时间戳，用本轮口播/用户消息时间兜底，避免摘要时被当成 now()
            MessageTimeMetadata.setTimeMillis(chain.toolCallMessage(), dialogueTurn.toolChainCreatedAt());
            MessageTimeMetadata.setTimeMillis(chain.toolResponseMessage(), dialogueTurn.toolChainCreatedAt());
            tail.add(chain.toolCallMessage());
            tail.add(chain.toolResponseMessage());
        }
        if (dialogueTurn.getAssistantMessage() != null) {
            tail.add(dialogueTurn.getAssistantMessage());
        }
        if (currentTurn.get() == turn) {
            tail.forEach(conversation::add);
        } else {
            // 迟到的收尾：新一轮已开始，插回本轮用户消息之后
            conversation.insertAfterTurn(turn.userMessage, tail);
        }
    }

    /**
     * 播放器发完 tts stop：LLM 已完成、合成器也已把全部音频交给播放器的轮次到此才算完整播出，
     * 之后的打断（问候语、推送）与本轮无关。
     * 句间断流、工具提示播完、双向 TTS 首帧未到时的 stop 都不算结束：合成器仍活跃。
     */
    private void onPlaybackStopped() {
        Turn turn = currentTurn.get();
        if (turn != null && !synthesizerActive()) {
            turn.phase.compareAndSet(Phase.COMPLETED, Phase.CLOSED);
        }
    }

    private boolean synthesizerActive() {
        return synthesizer != null && synthesizer.isActive();
    }

    /** 按断合成 → 截断历史 → 停播的固定顺序打断 */
    public void interrupt() {
        if (synthesizer != null) {
            synthesizer.cancel();
        }
        try {
            onInterrupted();
        } catch (Exception e) {
            log.error("打断后收尾对话历史失败 - SessionId: {}", sessionId, e);
        }
        try {
            player.stop();
        } catch (Exception e) {
            log.warn("停止播放器失败 - SessionId: {}", sessionId, e);
        }
    }

    /** 非回复口播（如功能出错的一句话）：走单句入口，不接管本轮回复 */
    public void say(String text) {
        if (synthesizer != null && StringUtils.hasText(text)) {
            synthesizer.synthesize(text);
        }
    }

    /** 打断瞬间同步定格受影响轮次与已播文本并递增代次，捕获未及接管的挂起轮次 */
    public void markInterrupted() {
        interruptTarget.set(new InterruptTarget(currentTurn.get(), player.spokenText()));
        interruptEpoch.incrementAndGet();
    }

    /** 按已定格目标或当前实况截断对话历史，须在停合成后、停播放器前执行 */
    public void onInterrupted() {
        InterruptTarget target = interruptTarget.getAndSet(null);
        Turn turn = target != null ? target.turn() : currentTurn.get();
        if (turn == null || getSession() == null) {
            return;
        }
        interruptTurn(turn, target != null ? target.spokenText() : player.spokenText());
    }

    private void interruptTurn(Turn turn, String spokenText) {
        synchronized (turn) {
            Phase previous = turn.phase.getAndSet(Phase.INTERRUPTED);
            switch (previous) {
                case PREPARING, GENERATING -> {
                    finishInterruptedTurn(turn, spokenText);
                    // 句柄可能在 abort 的 cancel 之后才交给合成器，这里再 cancel 一次
                    if (synthesizer != null && currentTurn.get() == turn) {
                        synthesizer.cancel();
                    }
                }
                case COMPLETED -> truncateCompletedTurn(turn, spokenText);
                default -> turn.phase.set(previous);
            }
        }
    }

    private void finishInterruptedTurn(Turn turn, String spokenText) {
        DialogueContext.ToolCallSnapshot snapshot = getSession().getDialogueContext().snapshotToolCalls(turn.turnId);
        AssistantMessage assistant = StringUtils.hasText(spokenText) ? new AssistantMessage(spokenText) : null;
        DialogueTurn dialogueTurn = buildTurn(turn, assistant, null, snapshot, true);
        commitTurn(turn, dialogueTurn, snapshot != null ? snapshot.chains() : List.of());
    }

    /**
     * 阶段还是 COMPLETED 就说明没播完（播完会经 onPlaybackStopped 切到 CLOSED），
     * 直接按听到的文本截断，一个字没听到就删掉那条助手消息。
     */
    private void truncateCompletedTurn(Turn turn, String spokenText) {
        DialogueTurn completed = turn.completedTurn;
        if (completed == null || completed.getAssistantMessage() == null) {
            return;
        }
        // 合成器已空闲且播放器队列已全部下发：用户听到了完整回复
        if (!synthesizerActive() && player.isDrained()) {
            turn.phase.set(Phase.CLOSED);
            return;
        }
        AssistantMessage original = completed.getAssistantMessage();
        if (StringUtils.hasText(spokenText)) {
            AssistantMessage truncated = AssistantMessage.builder()
                    .content(spokenText)
                    .properties(original.getMetadata())
                    .build();
            conversation.replace(original, truncated);
        } else {
            conversation.remove(original);
        }
        listener.onDialogueTurnTruncated(conversation, completed.getAssistantMessageCreatedAt(), spokenText);
    }

    /**
     * 用户要开新话题：发起它的那一轮落库后清空内存里的历史，已落库的不动。
     * 不能在工具里当场清：本轮收尾时工具链和助手消息会接到空历史的开头，成了没有用户消息的一组
     *
     * @param turnId 发起的轮次，已不是当前轮（被打断后又开了一轮）就不管；null 按当前轮
     */
    public void startNewTopic(Long turnId) {
        Turn turn = currentTurn.get();
        if (turn == null || (turnId != null && turn.turnId != turnId)) {
            return;
        }
        synchronized (turn) {
            Phase phase = turn.phase.get();
            if (phase == Phase.PREPARING || phase == Phase.GENERATING) {
                turn.newTopic = true;
            } else {
                // 本轮已经收尾进了历史，整组都在，直接清
                conversation.clear();
            }
        }
    }

    /** 这段对话到此结束（设备断开、换了角色）：剩下的完整轮次压成摘要 */
    public void endConversation() {
        conversation.flush();
    }

    /**
     * STT 出结果到 chat 接管之间本轮也算活跃，连说的第二句才能打断第一句。
     * 返回当时的打断代次，chat 时校验：期间被打断过的轮次不再生成，只把用户消息记入历史。
     * 与 {@link #releaseTurn()} 成对调用。
     */
    public long prepareTurn() {
        pendingTurns.incrementAndGet();
        return interruptEpoch.get();
    }

    public void releaseTurn() {
        pendingTurns.decrementAndGet();
    }

    /**
     * 默认情况下，启用工具调用。
     * @param userMessage 纯文本用户消息（便利方法，不带结构化元数据）
     */
    public void chat(String userMessage){
        chat(userMessage, true);
    }

    /**
     * 接收纯文本。内部包装为不带 metadata 的 UserMessage。
     */
    public void chat(String userMessage, boolean useFunctionCall){
        chat(new UserMessage(userMessage), useFunctionCall);
    }

    public void chat(UserMessage userMessage, boolean useFunctionCall){
        chat(userMessage, useFunctionCall, interruptEpoch.get(), null);
    }

    /**
     * 主入口：带元数据（time/emotion 等在 UserMessage.metadata 里）的对话。
     * 入口就建立轮次并写入用户消息，之后任何时刻的打断都能正确收尾。
     * @param userMessage 已构造好的 Spring AI UserMessage，可附带 metadata
     * @param useFunctionCall 是否启用工具调用
     * @param epoch {@link #prepareTurn()} 返回的打断代次，不一致说明还没开口就被下一句打断
     * @param speech 引出本轮的那次说话，文字输入为 null
     */
    public void chat(UserMessage userMessage, boolean useFunctionCall, long epoch, SpeechTurn speech){
        ChatSession session = getSession();
        Instant now = DateUtils.instant();
        // 用户消息时间取 STT 出结果那一刻（构造时已写入）
        Turn turn = new Turn(now.toEpochMilli(), userMessage, MessageTimeMetadata.getTimeMillis(userMessage), speech);
        session.getDialogueContext().startTurn(turn.turnId);
        player.resetSpokenSentences();
        player.setOnPlaybackStopped(this::onPlaybackStopped);
        conversation.add(userMessage);
        currentTurn.set(turn);

        // 还没开口就被下一句打断：只记用户消息，留给下一轮一并回答
        if (epoch != interruptEpoch.get()) {
            interruptTurn(turn, "");
            return;
        }

        // 取工具表在订阅时才执行，准备期间被打断就不再调 LLM
        Flux<ChatResponse> chatResponseFlux = Flux.defer(() -> chatStream(turn, useFunctionCall));
        Flux<ChatToken> tokenFlux = TextChatService.toChatTokens(chatResponseFlux);
        // 设备对话管道：过滤掉思考内容，只将正式回复传给语音合成，括号舞台指示与元数据标签整组去掉
        Flux<String> speechFlux = SpeechTokenFilter.apply(tokenFlux.filter(ChatToken::isContent).map(ChatToken::text));
        synthesizer.synthesize(withErrorFallback(speechFlux), new TurnReplyTag(turn));
        // 订阅期间被打断时句柄尚未交给合成器，这里补一次 cancel
        if (turn.phase.get() == Phase.INTERRUPTED) {
            synthesizer.cancel();
        }
    }

    /**
     * LLM 一个字都没返回就失败时补一句口播，避免设备完全静默让用户干等。这句不是回复，走 {@link #say}。
     * 已经开口再失败则直接收尾——中途插一句道歉比沉默更突兀。
     */
    Flux<String> withErrorFallback(Flux<String> speechFlux) {
        AtomicBoolean answered = new AtomicBoolean(false);
        return speechFlux
                .doOnNext(text -> {
                    if (StringUtils.hasText(text)) {
                        answered.set(true);
                    }
                })
                .onErrorResume(error -> {
                    ChatSession session = getSession();
                    if (!answered.get() && faultNotifier != null && session != null) {
                        faultNotifier.replyFailed(session).ifPresent(this::say);
                    }
                    return Flux.empty();
                });
    }

    /** 检查当前 Persona 是否处于活跃状态（待处理/LLM/TTS/Player 任一层活跃） */
    public boolean isActive() {
        return pendingTurns.get() > 0 || synthesizerActive() || (player != null && player.hasContent());
    }

    /** 送给判定用的会话消息：裸文本快照，元数据前缀由渲染方按需装配 */
    public List<Message> conversationMessages() {
        return conversation.rawMessages();
    }

    /** 挂上播完关会话钩子后直接合成退出话术，不经大模型 */
    public void sendFarewell(String farewell) {
        ChatSession session = getSession();
        if (session == null || !session.isAudioChannelOpen()) {
            return;
        }
        endAfterReply(session);
        synthesizer.synthesize(farewell);
    }

    /** 这一轮说完就关会话，退出工具用它；告别期间只放行打断、goodbye 与设备 MCP 应答 */
    public void endAfterReply() {
        ChatSession session = getSession();
        if (session != null) {
            endAfterReply(session);
        }
    }

    private void endAfterReply(ChatSession session) {
        DialogueContext context = session.getDialogueContext();
        context.beginFarewell();
        // 播完或被打断时关会话；收尾（打断在途轮次、flush）由 closeSession 里的 PersonaCleanup 做
        player.setFunctionAfterChat(() -> {
            if (context.claimFarewellClose()) {
                sessionManager.closeSession(session);
            }
        });
    }
}
