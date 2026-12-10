package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.communication.domain.AudioParams;
import com.xiaozhi.communication.domain.iot.IotDescriptor;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.tool.mcp.device.DeviceMcpHolder;
import com.xiaozhi.dialogue.runtime.DialogueContext;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.utils.DateUtils;
import lombok.Getter;
import lombok.Setter;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public abstract class ChatSession {
    /**
     * 当前会话的sessionId
     */
    @Getter
    @Setter
    protected volatile String sessionId;
    /** 不可变设备快照，变更时经 SessionManager.refreshDevice 整体替换 */
    @Getter
    @Setter
    protected volatile DeviceBO device;

    /** 会话级对话状态容器，新增对话状态加在其上 */
    @Getter
    private final DialogueContext dialogueContext = new DialogueContext();

    /**
     * 设备iot信息
     */
    @Getter
    private final Map<String, IotDescriptor> iotDescriptors = new ConcurrentHashMap<>();

    /**
     * 设备服务端状态机。
     * IDLE 和 LISTENING 状态允许触发不活跃超时。
     */
    private final AtomicReference<DeviceState> deviceState = new AtomicReference<>(DeviceState.IDLE);

    public DeviceState getDeviceState() {
        return deviceState.get();
    }

    /** 切到新状态 */
    public void transitionTo(DeviceState newState) {
        if (newState == null) {
            return;
        }
        DeviceState oldState = deviceState.getAndSet(newState);
        if (oldState != newState) {
            log.debug("状态转换: {} -> {} - SessionId: {}", oldState, newState, sessionId);
        }
    }

    /** 条件状态转换，避免与播放器并发切换互相覆盖 */
    public boolean transitionIf(DeviceState expected, DeviceState newState) {
        if (!deviceState.compareAndSet(expected, newState)) {
            return false;
        }
        log.debug("状态转换: {} -> {} - SessionId: {}", expected, newState, sessionId);
        return true;
    }

    /** 监听模式（auto、manual、realtime） */
    @Getter
    @Setter
    protected volatile ListenMode mode;
    /**
     * 设备 hello 声明的音频参数，仅作诊断记录，不改变服务端处理格式。
     */
    @Getter
    @Setter
    protected volatile AudioParams deviceAudioParams;
    /**
     * 会话的音频数据流。
     * 保留在 ChatSession 而非 Persona：audioSinks 是 VAD 驱动的音频输入缓冲，
     * 生命周期跟"用户说话的起止"绑定（生产者是 DialogueService/VAD，消费者是 STT），
     * 属于传输层关注，与 Persona（AI 能力运行时）生命周期不同。
     * 移入 Persona 会增加 null 判断复杂度而无收益。
     */
    @Getter
    protected volatile Sinks.Many<byte[]> audioSinks;
    /** 串行化 audioSinks 写入与终结，避免并发 tryEmit 触发 FAIL_NON_SERIALIZED 丢收句信号 */
    private final Object audioSinkLock = new Object();
    /** 唤醒词只有一小段，超过这个帧数说明是异常流量 */
    private static final int MAX_WAKE_WORD_FRAMES = 100;
    /**
     * 唤醒词前置音频：设备在 listen/start 之前补发的 Opus 包，此时 VAD 尚未初始化。
     * 仅做采集，不进识别链路——送进去会被识别成唤醒词再触发一轮多余对话。
     */
    private final List<byte[]> wakeWordAudio = new ArrayList<>();
    /**
     * 会话的最后有效活动时间，只经 markActive 更新
     */
    @Getter
    private volatile Instant lastActivityTime;

    /** 会话空闲超时秒数，0 表示不自动结束 */
    @Getter
    private volatile int inactiveTimeoutSeconds = RoleBO.DEFAULT_INACTIVE_TIMEOUT_SECONDS;

    /** 当前角色的断句阈值，开始聆听时交给 VAD */
    @Getter
    private volatile VadService.Thresholds vadThresholds = VadService.Thresholds.DEFAULTS;

    /** 防止高频扫描重复触发告别语和关闭流程。 */
    private final AtomicBoolean inactivityClosing = new AtomicBoolean(false);

    public Persona getPersona() {
        return dialogueContext.getPersona();
    }

    public Player getPlayer() {
        return dialogueContext.getPlayer();
    }

    public ToolsSessionHolder getToolsSessionHolder() {
        return dialogueContext.getToolsSessionHolder();
    }

    public List<ToolCallback> getToolCallbacks() {
        return dialogueContext.getToolCallbacks();
    }

    public void addToolCallDetail(Long turnId, String name, String args, String result) {
        dialogueContext.addToolCallDetail(turnId, name, args, result);
    }

    public boolean isFunctionCalled() {
        return dialogueContext.isFunctionCalled();
    }

    @Getter
    private final DeviceMcpHolder deviceMcpHolder = new DeviceMcpHolder();

    public ChatSession(String sessionId) {
        this.sessionId = sessionId;
        this.lastActivityTime = DateUtils.instant();
    }

    /** 会话有了有效活动（设备说话、下行播放），不活跃检查从这一刻重新计时 */
    public void markActive() {
        this.lastActivityTime = DateUtils.instant();
    }

    /** 按角色的会话策略只从这里写入；默认值由读路径补好 */
    public void applyRolePolicy(RoleBO role) {
        this.inactiveTimeoutSeconds = role.getInactiveTimeoutSeconds();
        this.vadThresholds = VadService.Thresholds.of(role);
    }

    public boolean tryBeginInactiveClose() {
        return inactivityClosing.compareAndSet(false, true);
    }

    public void resetInactiveClosing() {
        inactivityClosing.set(false);
    }

    public void clearAudioSinks() {
        closeAudioStream();
        transitionTo(DeviceState.IDLE);
    }

    // ========== 音频流管理方法（从 SessionManager 迁入） ==========

    /**
     * 创建新的音频数据流
     */
    public void createAudioStream() {
        synchronized (audioSinkLock) {
            this.audioSinks = Sinks.many().multicast().onBackpressureBuffer();
        }
    }

    /**
     * 发送音频数据到流
     */
    public void sendAudioData(byte[] data) {
        synchronized (audioSinkLock) {
            if (audioSinks != null) {
                audioSinks.tryEmitNext(data);
            }
        }
    }

    /**
     * 完成音频流（通知下游数据发送完毕）
     */
    public void completeAudioStream() {
        synchronized (audioSinkLock) {
            if (audioSinks != null) {
                checkCompleted(audioSinks.tryEmitComplete());
            }
        }
    }

    /** 先终结流再清空引用，避免下游 STT 永远等不到结束信号 */
    public void closeAudioStream() {
        synchronized (audioSinkLock) {
            Sinks.Many<byte[]> sink = this.audioSinks;
            this.audioSinks = null;
            if (sink != null) {
                checkCompleted(sink.tryEmitComplete());
            }
        }
    }

    /** 收句信号丢了，识别就一直等不到结束；已经结束过的不算 */
    private void checkCompleted(Sinks.EmitResult result) {
        if (result.isFailure() && result != Sinks.EmitResult.FAIL_TERMINATED) {
            log.warn("音频流的结束信号没发出去，结果: {} - SessionId: {}", result, sessionId);
        }
    }

    /**
     * 采集唤醒词前置音频。设备只补发唤醒词那一小段，超出上限说明是异常流量，丢弃。
     */
    public void addWakeWordAudio(byte[] opusData) {
        synchronized (wakeWordAudio) {
            if (wakeWordAudio.size() < MAX_WAKE_WORD_FRAMES) {
                wakeWordAudio.add(opusData);
            }
        }
    }

    /**
     * 取出并清空唤醒词前置音频
     */
    public List<byte[]> drainWakeWordAudio() {
        synchronized (wakeWordAudio) {
            if (wakeWordAudio.isEmpty()) {
                return List.of();
            }
            List<byte[]> frames = new ArrayList<>(wakeWordAudio);
            wakeWordAudio.clear();
            return frames;
        }
    }

    /**
     * 会话连接是否打开中
     *
     * @return
     */
    public abstract boolean isOpen();

    /**
     * 音频通道是否打开可用
     *
     * @return
     */
    public abstract boolean isAudioChannelOpen();

    public abstract void close();

    public abstract void sendTextMessage(String message);

    /**
     * @param timestamp 帧时间戳，随传输层帧头下发，设备会在上行帧中回显，用于服务端 AEC 对齐
     */
    public abstract void sendBinaryMessage(byte[] message, long timestamp);

    /**
     * 平台主动下发helloMessage
     * 一般用于会话激活
     */
    public void sendHelloMessage() {
    }

    /** 连上时写库的设备状态 */
    public abstract String deviceStateOnConnect();

    /** 会话结束时写库的设备状态 */
    public abstract String deviceStateOnClose();
}
