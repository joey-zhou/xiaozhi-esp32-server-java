package com.xiaozhi.communication.message;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.dialogue.event.TtsPlaybackCompletedEvent;
import com.xiaozhi.utils.JsonUtil;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class MessageSender {

    private final ApplicationEventPublisher eventPublisher;

    public MessageSender(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    public void sendTtsMessage(ChatSession session, String text, String state) {
        if (session == null || !session.isOpen()) {
            return;
        }
        ObjectNode messageJson = JsonUtil.objectNode();
        messageJson.put("session_id", session.getSessionId());
        messageJson.put("type", "tts");
        messageJson.put("state", state);
        if (text != null) {
            messageJson.put("text", text);
        }

        String jsonMessage = messageJson.toString();
        sendTextMessage(session, jsonMessage);

        if ("stop".equals(state)) {
            eventPublisher.publishEvent(new TtsPlaybackCompletedEvent(this, session.getSessionId()));
        }
    }

    public void sendSttMessage(ChatSession session, String text) {
        if (session == null || !session.isOpen()) {
            return;
        }
        ObjectNode messageJson = JsonUtil.objectNode();
        messageJson.put("session_id", session.getSessionId());
        messageJson.put("type", "stt");
        messageJson.put("text", text);

        String jsonMessage = messageJson.toString();
        sendTextMessage(session, jsonMessage);
    }

    public void sendIotCommandMessage(ChatSession session, List<Map<String, Object>> commands) {
        if (session == null || !session.isOpen()) {
            return;
        }
        ObjectNode messageJson = JsonUtil.objectNode();
        messageJson.put("session_id", session.getSessionId());
        messageJson.put("type", "iot");
        messageJson.set("commands", JsonUtil.toTree(commands));

        String jsonMessage = messageJson.toString();
        sendTextMessage(session, jsonMessage);
    }

    public void sendEmotion(ChatSession session, String emotion) {
        if (session == null || !session.isOpen()) {
            return;
        }
        ObjectNode messageJson = JsonUtil.objectNode();
        messageJson.put("session_id", session.getSessionId());
        messageJson.put("type", "llm");
        messageJson.put("emotion", emotion);
        messageJson.put("text", emotion);
        String jsonMessage = messageJson.toString();
        sendTextMessage(session, jsonMessage);
    }

    public void sendTextMessage(ChatSession chatSession, String message) {
        try {
            if (chatSession == null || !chatSession.isOpen()) {
                return;
            }
            log.debug("下行消息: {} - SessionId: {}", message, chatSession.getSessionId());
            chatSession.sendTextMessage(message);
        } catch (Exception e) {
            throw new RuntimeException("发送消息失败, 消息内容: " + message, e);
        }
    }

    public void sendBinaryMessage(ChatSession chatSession, byte[] opusFrame, long timestamp) {
        try {
            if (chatSession == null || !chatSession.isOpen()) {
                return;
            }
            chatSession.sendBinaryMessage(opusFrame, timestamp);
        } catch (Exception e) {
            throw new RuntimeException("发送音频消息失败, 消息内容", e);
        }
    }
}
