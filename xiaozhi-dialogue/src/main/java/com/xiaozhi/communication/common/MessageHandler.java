package com.xiaozhi.communication.common;

import com.xiaozhi.communication.WebChatDevice;
import com.xiaozhi.communication.domain.*;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.dialogue.DialogueService;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.llm.tool.device.IotService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.tool.mcp.device.DeviceMcpService;
import com.xiaozhi.dialogue.runtime.BindingNotifier;
import com.xiaozhi.communication.domain.ListenState;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.role.service.RoleService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;

import java.util.Optional;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class MessageHandler {
    @Resource
    private DeviceService deviceService;

    @Resource
    private VadService vadService;

    @Resource
    private SessionManager sessionManager;

    @Resource
    private DialogueService dialogueService;

    @Resource
    private IotService iotService;

    @Resource
    private RoleService roleService;

    @Resource
    private AecService aecService;

    @Resource
    private DeviceRegistry deviceRegistry;

    @Resource
    private InstanceIdHolder instanceIdHolder;

    @Resource
    private RedisBroadcast redisBroadcast;

    @Resource
    private BindingNotifier bindingNotifier;

    @Resource
    private DeviceMcpService deviceMcpService;

    /**
     * 处理连接建立事件.
     *
     * @param chatSession
     * @param deviceIdAuth
     */
    public void afterConnection(ChatSession chatSession, String deviceId) {
        String sessionId = chatSession.getSessionId();
        sessionManager.registerSession(sessionId, chatSession);

        // 跨实例幽灵会话清理：带上当前 sessionId 作为排除项，避免广播晚到误关新连接
        String previousInstance = deviceRegistry.getInstance(deviceId);
        if (previousInstance != null && !previousInstance.equals(instanceIdHolder.getInstanceId())) {
            log.info("设备 {} 之前在实例 {} 上，通知旧实例清理幽灵会话", deviceId, previousInstance);
            redisBroadcast.closeDeviceSession(deviceId, sessionId);
        }

        DeviceBO device = Optional.ofNullable(deviceService.getBO(deviceId)).orElse(new DeviceBO());
        device.setDeviceId(deviceId);
        device.setSessionId(sessionId);
        sessionManager.registerDevice(sessionId, device);
        if (device.getRoleId() != null) {
            initializeBoundDevice(chatSession, device);
        }
    }

    /**
     * 初始化已绑定的设备
     *
     * @param chatSession 聊天会话
     * @param device 设备信息
     */
    private void initializeBoundDevice(ChatSession chatSession, DeviceBO device) {
        RoleBO role = roleService.getBO(device.getRoleId());
        if (role == null) {
            throw new IllegalStateException("角色不存在");
        }
        dialogueService.prepareSession(chatSession, device, role);
        sessionManager.updateDeviceState(chatSession, chatSession.deviceStateOnConnect());
    }

    /**
     * 处理连接关闭事件.
     *
     * @param sessionId
     */
    public void afterConnectionClosed(String sessionId) {
        sessionManager.closeSession(sessionId);
    }

    public void handleBinaryMessage(String sessionId, byte[] opusData) {
        handleBinaryMessage(sessionId, opusData, 0);
    }

    /**
     * @param timestamp 设备回显的下行帧时间戳，0 表示无；供服务端 AEC 对齐使用
     */
    public void handleBinaryMessage(String sessionId, byte[] opusData, long timestamp) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        if ((chatSession == null || !chatSession.isOpen()) && !vadService.isSessionInitialized(sessionId)) {
            return;
        }
        dialogueService.processAudioData(chatSession, opusData, timestamp);
    }

    /**
     * 处理未绑定设备
     * @return true 如果设备自动绑定成功，false 如果需要生成验证码
     */
    public boolean handleUnboundDevice(String sessionId, DeviceBO device) {
        String deviceId;
        if (device == null || device.getDeviceId() == null) {
            return false;
        }
        deviceId = device.getDeviceId();
        
        // 网页聊天的虚拟设备没绑角色时，绑到用户的默认角色
        Integer userId = WebChatDevice.userIdOf(deviceId);
        if (userId != null) {
            try {
                RoleBO defaultRole = roleService.getDefaultOrFirstBO(userId);
                Integer defaultRoleId = defaultRole != null ? defaultRole.getRoleId() : null;
                
                if (defaultRoleId != null) {
                    // 创建虚拟设备并绑定到默认角色
                    deviceService.registerWebChat(userId, defaultRoleId);
                    log.info("网页聊天设备已绑定默认角色，角色ID: {} - DeviceId: {}", defaultRoleId, deviceId);
                    
                    // 重新查询设备信息
                    DeviceBO boundDevice = deviceService.getBO(deviceId);
                    if (boundDevice != null) {
                        // 更新会话中的设备信息
                        boundDevice.setSessionId(sessionId);
                        sessionManager.registerDevice(sessionId, boundDevice);
                        
                        // 获取会话对象
                        ChatSession chatSession = sessionManager.getSession(sessionId);
                        if (chatSession != null && chatSession.isOpen()) {
                            // 初始化设备会话（与afterConnection中的逻辑一致）
                            initializeBoundDevice(chatSession, boundDevice);
                        }
                        
                        // 设备已绑定并初始化完成，返回true表示可以继续处理消息
                        return true;
                    }
                } else {
                    log.warn("用户没有可用的角色，网页聊天设备无法自动绑定 - UserId: {}", userId);
                }
            } catch (Exception e) {
                log.error("网页聊天设备自动绑定失败 - DeviceId: {}", deviceId, e);
            }
        }
        
        ChatSession chatSession = sessionManager.getSession(sessionId);
        if (chatSession != null && chatSession.isOpen()) {
            bindingNotifier.notifyUnbound(chatSession, device);
        }

        // 返回false表示需要验证码流程，不继续处理当前消息
        return false;
    }

    /**
     * hello 之后的会话侧处理：取消遗留告别态，记下设备声明的回声消除与音频参数；
     * 设备声明了 MCP 且已绑角色时，在后台初始化设备 MCP 工具
     */
    public void afterHello(ChatSession session, HelloMessage message) {
        session.getDialogueContext().cancelFarewell();
        if (aecService != null) {
            boolean required = message.getFeatures() != null && Boolean.TRUE.equals(message.getFeatures().getAec());
            aecService.setServerAecRequired(session.getSessionId(), required);
        }
        applyAudioParams(session, message.getAudioParams());
        if (message.getFeatures() != null && Boolean.TRUE.equals(message.getFeatures().getMcp())) {
            Thread.startVirtualThread(() -> initializeDeviceMcp(session));
        }
    }

    /**
     * 记录设备声明的音频参数，与服务端固定的处理格式不一致时告警。
     * 服务端不按设备参数重配链路（Opus 编解码采样率无关，设备侧会自行重采样到硬件采样率）。
     */
    private void applyAudioParams(ChatSession session, AudioParams deviceParams) {
        if (deviceParams == null) {
            return;
        }
        session.setDeviceAudioParams(deviceParams);
        String mismatch = deviceParams.mismatchAgainstServer();
        if (mismatch != null) {
            log.warn("设备音频参数与服务端不一致，可能影响识别或播放 - SessionId: {}, {}", session.getSessionId(), mismatch);
        }
    }

    private void initializeDeviceMcp(ChatSession session) {
        DeviceBO device = session.getDevice();
        if (device == null || device.getRoleId() == null) {
            return;
        }
        try {
            deviceMcpService.initialize(session);
        } catch (Exception e) {
            log.warn("初始化设备 MCP 工具失败 - SessionId: {}", session.getSessionId(), e);
        }
    }

    private void handleListenMessage(ChatSession chatSession, ListenMessage message) {
        String sessionId = chatSession.getSessionId();
        log.debug("收到listen消息, State: {}, Mode: {} - SessionId: {}", message.getState(), message.getMode(), sessionId);

        // stop 消息不带 mode，避免覆盖本轮模式
        if (message.getMode() != null) {
            chatSession.setMode(message.getMode());
        }

        switch (message.getState()) {
            case ListenState.START -> dialogueService.startListening(chatSession);
            case ListenState.STOP -> dialogueService.stopListening(chatSession);
            case ListenState.TEXT -> dialogueService.acceptText(chatSession, message.getText());
            case ListenState.DETECT -> dialogueService.detectWakeWord(chatSession, message.getText());
            default -> log.warn("未知的listen状态: {} - SessionId: {}", message.getState(), sessionId);
        }
    }

    private void handleAbortMessage(ChatSession session, AbortMessage message) {
        log.info("设备要求中止对话，原因: {} - SessionId: {}", message.getReason(), session.getSessionId());
        dialogueService.abortDialogue(session, AbortReason.DEVICE_ABORT);
    }

    private void handleIotMessage(ChatSession chatSession, IotMessage message) {
        if (message.getDescriptors() != null) {
            log.debug("收到IoT设备描述信息: {} - SessionId: {}", message.getDescriptors(), chatSession.getSessionId());
            iotService.handleDeviceDescriptors(chatSession.getSessionId(), message.getDescriptors());
        }
        if (message.getStates() != null) {
            iotService.handleDeviceStates(chatSession.getSessionId(), message.getStates());
        }
    }

    private void handleGoodbyeMessage(ChatSession session, GoodbyeMessage message) {
        if (!session.isAudioChannelOpen()) {
            return;
        }
        dialogueService.abortDialogue(session, AbortReason.DEVICE_GOODBYE);
        sessionManager.closeSession(session);
    }

    public void handleMessage(Message msg, String sessionId) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        if (chatSession == null) {
            return;
        }
        // 告别语播放中只放行 abort、goodbye 与设备 MCP 应答
        if (chatSession.getDialogueContext().isInFarewell()
                && !(msg instanceof AbortMessage || msg instanceof GoodbyeMessage || msg instanceof DeviceMcpMessage)) {
            return;
        }
        switch (msg) {
            case ListenMessage m -> handleListenMessage(chatSession, m);
            case IotMessage m -> handleIotMessage(chatSession, m);
            case AbortMessage m -> handleAbortMessage(chatSession, m);
            case GoodbyeMessage m -> handleGoodbyeMessage(chatSession, m);
            case DeviceMcpMessage m -> deviceMcpService.acceptResponse(chatSession, m);
            default -> {
            }
        }
    }
}
