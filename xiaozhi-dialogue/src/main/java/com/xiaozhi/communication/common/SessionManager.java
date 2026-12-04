package com.xiaozhi.communication.common;

import com.xiaozhi.communication.server.websocket.WebSocketSession;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.handler.PersonaCleanup;
import com.xiaozhi.dialogue.event.ChatAudioOpenedEvent;
import com.xiaozhi.dialogue.event.ChatSessionClosedEvent;
import com.xiaozhi.dialogue.event.DeviceOnlineEvent;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.utils.DateUtils;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import lombok.extern.slf4j.Slf4j;
/** 会话注册表：负责会话注册、查找、注销、关闭与设备索引管理 */
@Slf4j
@Service
public class SessionManager {
    private final ConcurrentHashMap<String, ChatSession> sessions = new ConcurrentHashMap<>();

    /** deviceId → sessionId 反向索引，O(1) 查找设备所在会话 */
    private final ConcurrentHashMap<String, String> deviceIdToSessionId = new ConcurrentHashMap<>();

    // 存储验证码生成状态
    private final ConcurrentHashMap<String, Boolean> captchaState = new ConcurrentHashMap<>();

    /** 上一次运行遗留在本实例名下的设备，容器就绪后据此补偿状态 */
    private volatile Set<String> staleDeviceIds = Set.of();

    // 服务关闭标志，关闭期间跳过设备状态写库（启动时会 bulk reset，无需重复写）
    private volatile boolean shuttingDown = false;

    @Resource
    private ApplicationContext applicationContext;

    @Resource
    @Lazy
    private DeviceService deviceService;

    @Resource
    private DeviceRegistry deviceRegistry;

    // 音频服务反向依赖会话注册表，这里按需取代理避免构造期成环
    @Resource
    @Lazy
    private VadService vadService;

    @Resource
    @Lazy
    private AecService aecService;

    @Resource
    private InstanceIdHolder instanceIdHolder;

    @Resource
    private PersonaCleanup personaCleanup;

    @PostConstruct
    public void init() {
        // 快照取在容器开始接客之前：此刻还挂在本实例名下的，只可能是上一次运行的遗留
        try {
            staleDeviceIds = deviceRegistry.getOwnDeviceIds();
        } catch (Exception e) {
            log.warn("读取本实例遗留设备失败，跳过遗留设备重置", e);
        }
        log.info("项目启动，instanceId: {}, 本实例遗留设备 {} 个",
                instanceIdHolder.getInstanceId(), staleDeviceIds.size());
    }

    /** 容器就绪后把上次运行遗留且尚未重连的设备补写离线并解绑路由 */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void resetStaleDevices() {
        try {
            Set<String> pending = new HashSet<>(staleDeviceIds);
            staleDeviceIds = Set.of();
            pending.removeAll(deviceIdToSessionId.keySet());
            if (pending.isEmpty()) {
                return;
            }
            deviceService.batchUpdateState(pending, DeviceBO.DEVICE_STATE_OFFLINE);
            for (String deviceId : pending) {
                if (!deviceIdToSessionId.containsKey(deviceId)) {
                    deviceRegistry.unbind(deviceId);
                }
            }
        } catch (Exception e) {
            log.error("项目启动时重置设备状态失败", e);
        }
    }

    public boolean isShuttingDown() {
        return shuttingDown;
    }

    /** 在 @PreDestroy 之前置位停机标志，避免停机断链批量写库 */
    @EventListener(ContextClosedEvent.class)
    public void onContextClosed() {
        shuttingDown = true;
    }

    /**
     * 打开音频通道（供Handler调用）
     */
    public void openAudioChannel(String sessionId, String deviceId) {
        ChatSession session = sessions.get(sessionId);
        if (session != null) {
            session.resetInactiveClosing();
        }
    }

    /** 重读库并整体替换会话上的设备快照，设备已删时保持原样并返回 null */
    public DeviceBO refreshDevice(ChatSession session) {
        DeviceBO current = session.getDevice();
        if (current == null) {
            return null;
        }
        DeviceBO fresh = deviceService.getBO(current.getDeviceId());
        if (fresh != null) {
            fresh.setSessionId(session.getSessionId());
            session.setDevice(fresh);
        }
        return fresh;
    }

    // ========== 会话注册与获取 ==========

    public void registerSession(String sessionId, ChatSession chatSession) {
        sessions.put(sessionId, chatSession);
    }

    public void removeSession(String sessionId) {
        ChatSession removed = sessions.remove(sessionId);
        if (removed != null && removed.getDevice() != null) {
            // 只清自己建立的映射，设备重连后旧连接关闭不能删掉新会话的映射
            deviceIdToSessionId.remove(removed.getDevice().getDeviceId(), sessionId);
        }
    }

    public ChatSession getSession(String sessionId) {
        return sessions.get(sessionId);
    }

    public ChatSession getSessionByDeviceId(String deviceId) {
        String sessionId = deviceIdToSessionId.get(deviceId);
        if (sessionId == null) {
            return null;
        }
        ChatSession session = sessions.get(sessionId);
        if (session != null) {
            return session;
        }
        deviceIdToSessionId.remove(deviceId, sessionId);
        return null;
    }

    /**
     * 获取所有会话（供 InactiveSessionChecker 等遍历使用）
     */
    public Collection<ChatSession> getAllSessions() {
        return sessions.values();
    }

    // ========== 会话关闭 ==========

    /**
     * 连接关闭时写入设备离线状态。服务关闭期间跳过，启动时会批量重置。
     */
    private void updateDeviceStateOnClose(ChatSession chatSession) {
        DeviceBO device = chatSession.getDevice();
        if (device == null || isShuttingDown()) {
            return;
        }
        String sessionId = chatSession.getSessionId();
        String deviceId = device.getDeviceId();
        String newState = DeviceBO.DEVICE_STATE_OFFLINE;
        Thread.startVirtualThread(() -> {
            try {
                // 设备已在新连接上重连时不覆盖新会话的状态
                ChatSession currentSession = getSessionByDeviceId(deviceId);
                if (currentSession != null && !sessionId.equals(currentSession.getSessionId())) {
                    return;
                }
                deviceService.updateState(deviceId, newState);
            } catch (Exception e) {
                log.warn("更新设备状态失败 - DeviceId: {}", deviceId, e);
            }
        });
    }

    public void closeSession(String sessionId) {
        ChatSession chatSession = sessions.get(sessionId);
        if (chatSession != null) {
            closeSession(chatSession);
        }
    }

    public void closeSession(ChatSession chatSession) {
        if (chatSession == null) {
            return;
        }
        try {
            // 写库须在摘出注册表前触发，确保 goodbye/超时等路径能正确落库状态
            updateDeviceStateOnClose(chatSession);
            personaCleanup.cleanup(chatSession);
            vadService.resetSession(chatSession.getSessionId());
            aecService.resetSession(chatSession.getSessionId());

            if (chatSession instanceof WebSocketSession) {
                removeSession(chatSession.getSessionId());
            }
            if (chatSession.getDevice() != null) {
                String deviceId = chatSession.getDevice().getDeviceId();
                ChatSession bound = getSessionByDeviceId(deviceId);
                if (bound == null || bound.getSessionId().equals(chatSession.getSessionId())) {
                    deviceRegistry.unbindIfOwned(deviceId);
                }
            }
            if (chatSession.isAudioChannelOpen()) {
                chatSession.close();
                String closeDeviceId = chatSession.getDevice() != null ? chatSession.getDevice().getDeviceId() : null;
                applicationContext.publishEvent(new ChatSessionClosedEvent(this, chatSession.getSessionId(), closeDeviceId));
            }
            chatSession.clearAudioSinks();
        } catch (Exception e) {
            log.error("清理会话资源时发生错误 - SessionId: {}", chatSession.getSessionId(), e);
        }
    }

    // ========== 设备注册 ==========

    public void registerDevice(String sessionId, DeviceBO device) {
        if (device == null || device.getDeviceId() == null) {
            log.warn("注册设备失败，设备或设备号为空 - SessionId: {}", sessionId);
            return;
        }
        ChatSession chatSession = sessions.get(sessionId);
        if (chatSession != null) {
            chatSession.setDevice(device);
            deviceIdToSessionId.put(device.getDeviceId(), sessionId);
            updateLastActivity(sessionId);
            deviceRegistry.bind(device.getDeviceId());
            applicationContext.publishEvent(new DeviceOnlineEvent(this, device.getDeviceId()));
        }
    }

    public void updateLastActivity(String sessionId) {
        ChatSession session = sessions.get(sessionId);
        if (session != null) {
            session.setLastActivityTime(DateUtils.instant());
        }
    }

    // ========== 跨会话查询 ==========

    public Optional<Conversation> findConversation(String deviceId) {
        ChatSession session = getSessionByDeviceId(deviceId);
        if (session != null && session.getPersona() != null) {
            return Optional.of(session.getPersona().getConversation());
        }
        return Optional.empty();
    }
}
