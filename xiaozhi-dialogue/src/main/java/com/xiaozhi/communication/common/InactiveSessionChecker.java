package com.xiaozhi.communication.common;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import com.xiaozhi.common.AppVirtualThreads;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.dialogue.runtime.TimeoutMessageSupplier;
import com.xiaozhi.utils.DateUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import lombok.extern.slf4j.Slf4j;
/** 定期扫描超时不活跃会话并批量续期设备注册心跳 */
@Slf4j
@Component
public class InactiveSessionChecker {

    static final int INACTIVE_CHECK_INTERVAL_SECONDS = 2;
    private static final int REGISTRY_REFRESH_INTERVAL_SECONDS = 60;

    // 两个周期任务各占一条线程，避免 Redis 变慢拖住不活跃扫描节奏
    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(2, AppVirtualThreads.factory("inactive-session-check-"));

    @Resource
    private SessionManager sessionManager;

    @Resource
    private DeviceRegistry deviceRegistry;

    /** 超时退出没人说过话，话术不能用应答式的告别语 */
    @Resource
    private TimeoutMessageSupplier timeoutMessages;

    @PostConstruct
    public void init() {
        scheduler.scheduleAtFixedRate(this::checkInactiveSessions,
                INACTIVE_CHECK_INTERVAL_SECONDS, INACTIVE_CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(this::refreshDeviceRegistry,
                REGISTRY_REFRESH_INTERVAL_SECONDS, REGISTRY_REFRESH_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void destroy() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    void checkInactiveSessions() {
        Instant now = DateUtils.instant();
        sessionManager.getAllSessions().forEach(session -> {
            try {
                checkInactiveSession(session, now);
            } catch (Exception e) {
                log.error("检查不活跃会话失败 - SessionId: {}", session.getSessionId(), e);
            }
        });
    }

    private void checkInactiveSession(ChatSession session, Instant now) {
        int timeoutSeconds = session.getInactiveTimeoutSeconds();
        if (timeoutSeconds <= 0 || !session.isAudioChannelOpen()) {
            return;
        }

        Instant lastActivity = session.getLastActivityTime();
        if (lastActivity == null) {
            return;
        }

        Duration timeout = Duration.ofSeconds(timeoutSeconds);
        Duration inactiveDuration = Duration.between(lastActivity, now);
        if (inactiveDuration.compareTo(timeout) < 0) {
            return;
        }
        if (session.getDeviceState() == DeviceState.SPEAKING
                || session.getDeviceState() == DeviceState.THINKING
                || !session.tryBeginInactiveClose()) {
            return;
        }

        log.info("会话已 {} 秒没有有效活动，发送超时提示并关闭 - SessionId: {}",
                inactiveDuration.getSeconds(), session.getSessionId());
        session.clearAudioSinks();
        Thread.startVirtualThread(() -> closeInactiveSession(session));
    }

    private void closeInactiveSession(ChatSession session) {
        try {
            var persona = session.getPersona();
            if (persona != null && session.isAudioChannelOpen()) {
                try {
                    persona.sendFarewell(timeoutMessages.get());
                    return;
                } catch (Exception e) {
                    log.warn("发送超时提示失败，直接关闭会话 - SessionId: {}", session.getSessionId(), e);
                }
            }
            sessionManager.closeSession(session);
        } catch (Exception e) {
            log.error("关闭不活跃会话失败 - SessionId: {}", session.getSessionId(), e);
        }
    }

    void refreshDeviceRegistry() {
        List<String> deviceIds = sessionManager.getAllSessions().stream()
                .map(ChatSession::getDevice)
                .filter(Objects::nonNull)
                .map(DeviceBO::getDeviceId)
                .filter(Objects::nonNull)
                .toList();
        try {
            deviceRegistry.refreshAll(deviceIds);
        } catch (Exception e) {
            log.warn("批量刷新设备注册心跳失败，设备数: {}", deviceIds.size(), e);
        }
    }
}
