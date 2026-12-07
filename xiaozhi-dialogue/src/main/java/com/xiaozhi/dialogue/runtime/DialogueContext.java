package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.utils.DateUtils;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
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
 * 会话级对话状态容器，与通信层的 {@code ChatSession} 解耦。
 */
@Slf4j
public class DialogueContext {

    /** 工具调用详情 */
    public record ToolCallInfo(String name, String arguments, String result) {}

    public record ToolCallSnapshot(List<ToolCallInfo> details, List<ToolChainPair> chains) {}

    /** 会话级组件装配锁，避免并发重复建出 Persona/Player/工具持有者 */
    private final ReentrantLock assemblyLock = new ReentrantLock();

    @Getter
    private volatile Persona persona;

    @Getter
    private volatile Player player;

    /** 本会话可用的工具，设备 MCP、IoT 在会话期内往里注册，换 Persona 时保留 */
    @Getter
    private volatile ToolsSessionHolder toolsSessionHolder;

    /** 正在进行的这次说话，起新一轮识别时整体换掉 */
    @Getter
    @Setter
    private volatile SpeechTurn speechTurn;

    /** 当前对话轮次中的工具调用详情列表，由 Persona 在轮次开始时重置 */
    private final List<ToolCallInfo> toolCallDetails = new ArrayList<>();

    /** 当前对话轮次中模型真实调用的工具链，按顺序累积 */
    private final List<ToolChainPair> toolChains = new ArrayList<>();

    /** 上次播报故障提示的时刻，用于按冷却间隔限流 */
    private final AtomicReference<Instant> lastFaultNoticeAt = new AtomicReference<>();

    /** 连续识别失败次数，识别成功一次清零 */
    private final AtomicInteger consecutiveSttFailures = new AtomicInteger();

    /** 正在给未绑定的设备播报怎么绑定，播完才放开下一次 */
    private final AtomicBoolean bindingNotice = new AtomicBoolean();

    /** 告别中：这一轮说完就关会话，期间报文与上行音频由闸门挡住 */
    private final AtomicBoolean farewell = new AtomicBoolean();

    /** 当前对话轮次标识（与 toolContext 同值），拦截打断后仍在同步跑完的旧轮工具记录误挂入新轮 */
    private long currentTurnId;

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

    /** 装配锁双重检查确保组件单次创建，建库期间不占用对象内置锁 */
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
        if (!isStaleTurn(turnId, name)) {
            toolCallDetails.add(new ToolCallInfo(name, arguments, result));
        }
    }

    public synchronized void addToolChain(Long turnId, AssistantMessage assistantMessage, ToolResponseMessage responseMessage) {
        if (!isStaleTurn(turnId, "toolChain")) {
            toolChains.add(new ToolChainPair(assistantMessage, responseMessage));
        }
    }

    /** 校验工具回写轮次是否已切换，防止打断前未停稳的同步工具污染新一轮 */
    private boolean isStaleTurn(Long turnId, String toolName) {
        if (turnId == null || turnId == currentTurnId) {
            return false;
        }
        log.debug("轮次已切换，丢弃过期的工具调用记录: tool={}, turnId={}, currentTurnId={}",
                toolName, turnId, currentTurnId);
        return true;
    }

    /** 仅当轮次号未变化时返回本轮工具快照，防止跨轮误读 */
    public synchronized ToolCallSnapshot snapshotToolCalls(long turnId) {
        if (currentTurnId != turnId) {
            return null;
        }
        return new ToolCallSnapshot(List.copyOf(toolCallDetails), List.copyOf(toolChains));
    }

    /** 入口重置本轮工具记录，覆盖打断/异常等无收尾回调路径 */
    public synchronized void startTurn(long turnId) {
        toolCallDetails.clear();
        toolChains.clear();
        currentTurnId = turnId;
    }

    /** 按冷却间隔 CAS 限流故障播报，防止识别持续异常时反复道歉 */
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

    /** 原子领取未绑定引导播报权，避免并发重复起播 */
    public boolean claimBindingNotice() {
        return bindingNotice.compareAndSet(false, true);
    }

    public void releaseBindingNotice() {
        bindingNotice.set(false);
    }

    /** 只由 Persona 的告别入口置位 */
    public void beginFarewell() {
        farewell.set(true);
    }

    public boolean isInFarewell() {
        return farewell.get();
    }

    /** 设备重新握手时取消告别态，使挂在播放器上的关会话回调失效 */
    public void cancelFarewell() {
        farewell.set(false);
    }

    /** 原子领取告别播完或被打断后的关会话权，防止重复关闭 */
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
