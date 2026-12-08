package com.xiaozhi.dialogue.llm.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.runtime.Persona;
import org.springframework.ai.chat.model.ToolContext;

/**
 * 全局工具按 toolContext 找到本轮所在的设备会话。会话已结束、没有 Persona 时返回 null，工具判空后回一句文本
 */
public final class ToolContextSessions {

    private ToolContextSessions() {
    }

    public static ChatSession sessionOf(SessionManager sessionManager, ToolContext toolContext) {
        Object sessionId = toolContext != null ? toolContext.getContext().get(ToolSession.CONTEXT_SESSION_ID) : null;
        return sessionId instanceof String id ? sessionManager.getSession(id) : null;
    }

    public static Persona personaOf(SessionManager sessionManager, ToolContext toolContext) {
        ChatSession session = sessionOf(sessionManager, toolContext);
        return session != null ? session.getPersona() : null;
    }
}
