package com.xiaozhi.communication.server.websocket;

import com.xiaozhi.communication.common.*;
import com.xiaozhi.communication.domain.*;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.dialogue.llm.tool.mcp.device.DeviceMcpService;
import com.xiaozhi.utils.JsonUtil;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.WebSocketSession;
import java.io.IOException;
import java.io.EOFException;
import java.nio.ByteBuffer;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class WebSocketHandler extends AbstractWebSocketHandler {
    @Resource
    private SessionManager sessionManager;

    @Resource
    private MessageHandler messageHandler;

    @Resource
    private DeviceMcpService deviceMcpService;

    /**
     * 单条下行消息的最长发送时间，超过即断开该连接。
     * 字段初值供未经 Spring 装配的调用方使用，容器内由配置覆盖。
     */
    @Value("${websocket.async-send-timeout:5000}")
    private int sendTimeLimitMs = 5000;

    /**
     * 单会话下行待发缓冲上限，超过按最旧优先丢弃。
     */
    @Value("${websocket.send-buffer-size-limit:524288}")
    private int sendBufferSizeLimit = 512 * 1024;

    /** 容器的异步发送超时与单会话装饰器用同一个值 */
    public int getSendTimeLimitMs() {
        return sendTimeLimitMs;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        String deviceId = (String) session.getAttributes().get(DeviceAuthHandshakeInterceptor.ATTR_DEVICE_ID);
        if (!StringUtils.hasText(deviceId)) {
            log.error("握手未给出设备ID，关闭连接 - SessionId: {}", session.getId());
            try {
                session.close(CloseStatus.BAD_DATA.withReason("设备ID为空"));
            } catch (IOException e) {
                log.warn("关闭WebSocket连接失败 - SessionId: {}", session.getId(), e);
            }
            return;
        }

        // 用装饰器串行化多线程下行写入，缓冲溢出丢最旧帧避免弱网直接掉线
        com.xiaozhi.communication.server.websocket.WebSocketSession chatSession =
                new com.xiaozhi.communication.server.websocket.WebSocketSession(
                        new ConcurrentWebSocketSessionDecorator(session, sendTimeLimitMs, sendBufferSizeLimit,
                                ConcurrentWebSocketSessionDecorator.OverflowStrategy.DROP));
        chatSession.setProtocolVersion(resolveProtocolVersion(
                parseVersion(session.getHandshakeHeaders().getFirst("Protocol-Version")), session.getId()));
        messageHandler.afterConnection(chatSession, deviceId);
        sessionManager.openAudioChannel(chatSession.getSessionId(), deviceId);
        log.info("WebSocket连接建立成功 - SessionId: {}, DeviceId: {}", session.getId(), deviceId);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        String sessionId = session.getId();
        ChatSession chatSession = sessionManager.getSession(sessionId);
        DeviceBO device = chatSession != null ? chatSession.getDevice() : null;

        try {
            Message msg = JsonUtil.fromJson(message.getPayload(), Message.class);
            if (msg == null) {
                log.warn("无法解析设备消息，已丢弃 - SessionId: {}", sessionId);
                return;
            }
            if (msg instanceof HelloMessage m) {
                handleHelloMessage(session, m);
            } else if (msg instanceof PingMessage || msg instanceof UnknownMessage) {
                return;
            } else {
                if (device == null || device.getRoleId() == null) {
                    if (!messageHandler.handleUnboundDevice(sessionId, device)) {
                        return;
                    }
                    device = chatSession != null ? chatSession.getDevice() : null;
                    if (device == null || device.getRoleId() == null) {
                        log.warn("自动绑定后设备信息异常 - SessionId: {}", sessionId);
                        return;
                    }
                }
                messageHandler.handleMessage(msg, sessionId);
            }
        } catch (Exception e) {
            log.error("处理设备文本消息失败 - SessionId: {}", sessionId, e);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        String sessionId = session.getId();
        ChatSession chatSession = sessionManager.getSession(sessionId);
        if (chatSession == null || chatSession.getDevice() == null) {
            return;
        }
        ByteBuffer buffer = message.getPayload();
        byte[] data = new byte[buffer.remaining()];
        buffer.get(data);
        int version = chatSession.getProtocolVersion();
        BinaryProtocolCodec.Frame frame = BinaryProtocolCodec.decode(version, data);
        if (frame == null) {
            // 设备声明的版本与实际帧格式不符，整个会话降回 v1 裸帧（收发同源，下行一并降级）
            log.warn("二进制帧与协议v{}不符，会话降级为v1 - SessionId: {}, 帧长: {}", version, sessionId, data.length);
            chatSession.setProtocolVersion(BinaryProtocolCodec.VERSION_V1);
            frame = new BinaryProtocolCodec.Frame(data, 0);
        }
        messageHandler.handleBinaryMessage(sessionId, frame.payload(), frame.timestamp());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        String sessionId = session.getId();
        messageHandler.afterConnectionClosed(sessionId);
        log.info("WebSocket连接关闭 - SessionId: {}, 状态: {}", sessionId, status);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        String sessionId = session.getId();
        if (isClientCloseRequest(exception)) {
            messageHandler.afterConnectionClosed(sessionId);
        } else {
            log.warn("WebSocket传输错误 - SessionId: {}", sessionId, exception);
        }
    }

    /**
     * 判断异常是否由客户端主动关闭连接导致
     */
    private boolean isClientCloseRequest(Throwable exception) {
        if (exception instanceof EOFException) {
            return true;
        }
        if (!(exception instanceof IOException)) {
            return false;
        }
        String message = exception.getMessage();
        return message != null && (message.contains("Connection reset")
                || message.contains("Broken pipe")
                || message.contains("Connection closed")
                || message.contains("远程主机强迫关闭了一个现有的连接"));
    }

    private void handleHelloMessage(WebSocketSession session, HelloMessage message) {
        String sessionId = session.getId();
        log.debug("收到hello: {} - SessionId: {}", message, sessionId);

        messageHandler.applyAecCapability(sessionId, message);

        ChatSession current = sessionManager.getSession(sessionId);
        if (current == null) {
            log.warn("会话未注册，hello响应无法下发 - SessionId: {}", sessionId);
            return;
        }
        int protocolVersion = current.getProtocolVersion();
        if (message.getVersion() != null) {
            protocolVersion = resolveProtocolVersion(message.getVersion(), sessionId);
            current.setProtocolVersion(protocolVersion);
        }

        messageHandler.applyAudioParams(sessionId, message.getAudioParams());

        HelloResponseMessage resp = new HelloResponseMessage()
                .setVersion(protocolVersion)
                .setTransport("websocket")
                .setSessionId(sessionId)
                .setAudioParams(AudioParams.serverCapability());

        try {
            current.sendTextMessage(JsonUtil.toJson(resp));
            if (message.getFeatures() != null && Boolean.TRUE.equals(message.getFeatures().getMcp())) {
                Thread.startVirtualThread(() -> {
                    DeviceBO device = current.getDevice();
                    if (device != null && device.getRoleId() != null) {
                        deviceMcpService.initialize(current);
                    }
                });
            }
        } catch (Exception e) {
            log.warn("发送hello响应失败 - SessionId: {}", sessionId, e);
        }
    }

    /**
     * 未声明或声明了不支持的版本时按 v1 裸帧处理
     */
    private int resolveProtocolVersion(Integer declared, String sessionId) {
        if (declared == null) {
            return BinaryProtocolCodec.VERSION_V1;
        }
        if (!BinaryProtocolCodec.isSupported(declared)) {
            log.warn("设备声明了不支持的协议版本v{}，按v1处理 - SessionId: {}", declared, sessionId);
            return BinaryProtocolCodec.VERSION_V1;
        }
        return declared;
    }

    private static Integer parseVersion(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

}
