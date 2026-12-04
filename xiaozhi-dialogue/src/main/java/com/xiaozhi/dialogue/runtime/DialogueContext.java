package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.dialogue.playback.Player;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import com.xiaozhi.utils.DateUtils;
import org.springframework.ai.tool.ToolCallback;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 对话上下文，承载一次对话会话中与对话逻辑直接相关的状态。
 * 从 ChatSession（通信层）中拆分出来，使通信层不再承载对话业务逻辑。
 */
@Slf4j
@Getter
@Setter
public class DialogueContext {

    /**
     * 会话级组件的装配锁：Persona、播放器、工具持有者的判空、创建与写回都在锁里做，
     * 同一会话只建一次；摘 Persona 也拿这把锁，装到一半的不会漏摘。建的过程要查库，所以不用 synchronized
     */
    @Getter(AccessLevel.NONE)
    private final ReentrantLock assemblyLock = new ReentrantLock();

    @Setter(AccessLevel.NONE)
    private volatile Persona persona;

    @Setter(AccessLevel.NONE)
    private volatile Player player;

    /** 本会话可用的工具，设备 MCP、IoT 在会话期内往里注册，换 Persona 时保留 */
    @Setter(AccessLevel.NONE)
    private volatile ToolsSessionHolder toolsSessionHolder;

    /**
     * 当前对话轮次的用户音频落盘结果（路径与时长）。落盘与上传异步执行，结果由该对象回填，
     * 详见 {@link UserSpeechAudio}。每轮换一个实例，本轮落库读的就是本轮那个。
     * 文本入口（没有语音）置空，否则那一轮会挂上前一轮的录音。
     */
    private volatile UserSpeechAudio userSpeechAudio;

    /**
     * 当前对话轮次中的工具调用详情列表（包括内置Function和MCP工具）
     * 由 XiaoZhiToolCallingManager 在执行工具时追加，由 Persona 在轮次开始时重置。
     */
    private final List<ToolCallInfo> toolCallDetails = new ArrayList<>();

    /**
     * 当前对话轮次中模型真实调用的工具链（tool_call 请求 + 工具执行结果）。
     * 一轮 tool loop 可能触发多次工具调用，故按顺序累积而非覆盖，否则只有最后一次能被持久化。
     */
    private final List<ToolChainPair> toolChains = new ArrayList<>();

    /**
     * 上次对用户播故障提示的时刻。识别坏掉时电视声、咳嗽也会被当成说话，每句都失败，
     * 不限流设备就会一直道歉
     */
    private final AtomicReference<Instant> lastFaultNoticeAt = new AtomicReference<>();

    /** 连续识别失败的次数，识别成功一次就清零 */
    private final AtomicInteger consecutiveSttFailures = new AtomicInteger();

    /** 告别中：这一轮说完就关会话，期间报文与上行音频由闸门挡住 */
    @Getter(AccessLevel.NONE)
    private final AtomicBoolean farewell = new AtomicBoolean();

    /**
     * 当前对话轮次标识，复用 toolContext 中已有的 conversationTimestamp。
     * <p>
     * 打断只会 dispose LLM 的 Flux，不会中断已在执行的 {@code toolCallback.call()}（同步阻塞、独立线程）。
     * 该工具仍会跑完并回写记录，若此时新一轮已经开始，记录就会错误地挂到新一轮上。
     * 因此工具调用发起时捕获当轮标识，回写前校验轮次未变，变了则丢弃 —— 与
     * {@link com.xiaozhi.dialogue.playback.ScheduledPlayer} 丢弃跨代残帧的做法一致。
     */
    private long currentTurnId;

    /**
     * 工具调用详情
     */
    public record ToolCallInfo(String name, String arguments, String result) {}

    public record ToolCallSnapshot(List<ToolCallInfo> details, List<ToolChainPair> chains) {}

    /** 没有 Persona 就用 builder 建一个装上，并发调用拿到同一个；只由 PersonaFactory 调用 */
    public Persona ensurePersona(Supplier<Persona> builder) {
        return ensure(() -> persona, builder, built -> persona = built);
    }

    /** 摘下当前 Persona 并返回，没有返回 null；只由 PersonaFactory 调用 */
    public Persona takePersona() {
        assemblyLock.lock();
        try {
            Persona taken = persona;
            persona = null;
            return taken;
        } finally {
            assemblyLock.unlock();
        }
    }

    public Player ensurePlayer(Supplier<Player> builder) {
        return ensure(() -> player, builder, built -> player = built);
    }

    public ToolsSessionHolder ensureToolsSessionHolder(Supplier<ToolsSessionHolder> builder) {
        return ensure(() -> toolsSessionHolder, builder, built -> toolsSessionHolder = built);
    }

    private <T> T ensure(Supplier<T> current, Supplier<T> builder, Consumer<T> install) {
        T existing = current.get();
        if (existing != null) {
            return existing;
        }
        assemblyLock.lock();
        try {
            existing = current.get();
            if (existing == null) {
                existing = builder.get();
                install.accept(existing);
            }
            return existing;
        } finally {
            assemblyLock.unlock();
        }
    }

    public synchronized void addToolCallDetail(Long turnId, String name, String arguments, String result) {
        if (isStaleTurn(turnId, name)) {
            return;
        }
        toolCallDetails.add(new ToolCallInfo(name, arguments, result));
    }

    public synchronized void addToolChain(Long turnId, AssistantMessage assistantMessage, ToolResponseMessage responseMessage) {
        if (isStaleTurn(turnId, "toolChain")) {
            return;
        }
        toolChains.add(new ToolChainPair(assistantMessage, responseMessage));
    }

    /**
     * 校验工具调用是否属于已过期的轮次。
     * turnId 为 null 时（非对话链路发起的调用）不做校验，按当前轮处理。
     */
    private boolean isStaleTurn(Long turnId, String toolName) {
        if (turnId == null) {
            return false;
        }
        if (turnId.longValue() != currentTurnId) {
            log.debug("轮次已切换，丢弃过期的工具调用记录: tool={}, turnId={}, currentTurnId={}",
                    toolName, turnId, currentTurnId);
            return true;
        }
        return false;
    }

    public synchronized ToolCallSnapshot snapshotToolCalls(long turnId) {
        if (currentTurnId != turnId) {
            return null;
        }
        return new ToolCallSnapshot(List.copyOf(toolCallDetails), List.copyOf(toolChains));
    }

    /**
     * 开始新轮次并重置工具调用状态。必须在每轮对话开始时调用，而非在轮次结束时清理：
     * 用户打断会 dispose LLM 的 Flux，轮次结束的聚合回调不会执行，残留记录会被
     * 累积到下一个正常完成的轮次上（表现为"一次回复里挂了好几次工具调用"）。
     * 在入口重置可覆盖 cancel / error / 超时等所有异常终止路径。
     *
     */
    public synchronized void startTurn(long turnId) {
        toolCallDetails.clear();
        toolChains.clear();
        currentTurnId = turnId;
    }

    /** 距上次故障提示超过 interval 才放行，并记下这一次 */
    public boolean claimFaultNotice(Duration interval) {
        Instant now = DateUtils.instant();
        Instant last = lastFaultNoticeAt.get();
        if (last != null && Duration.between(last, now).compareTo(interval) < 0) {
            return false;
        }
        return lastFaultNoticeAt.compareAndSet(last, now);
    }

    /** @return 记上这一次后的连续失败次数 */
    public int recordSttFailure() {
        return consecutiveSttFailures.incrementAndGet();
    }

    public void recordSttSuccess() {
        consecutiveSttFailures.set(0);
    }

    /** 只由 Persona 的告别入口调用 */
    public void beginFarewell() {
        farewell.set(true);
    }

    public boolean isInFarewell() {
        return farewell.get();
    }

    /** 设备重新 hello，告别作罢；已经挂在播放器上的收尾回调随之落空 */
    public void cancelFarewell() {
        farewell.set(false);
    }

    /** 告别播完或被打断时领取关会话的权利，已作罢或已领过的返回 false */
    public boolean claimFarewellClose() {
        return farewell.compareAndSet(true, false);
    }

    public synchronized boolean isFunctionCalled() {
        return !toolCallDetails.isEmpty();
    }

    public List<ToolCallback> getToolCallbacks() {
        return toolsSessionHolder.getAllFunction();
    }
}
