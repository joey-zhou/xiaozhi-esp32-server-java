package com.xiaozhi.dialogue.llm.handler;

import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.Persona;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/** 会话关闭前清理 Persona 相关资源（上游合成订阅、播放器）并收尾摘要 */
@Slf4j
@Component
public class PersonaCleanup {

    /** 由 SessionManager.closeSession 在移出注册表前直调，确保硬断线与主动关闭路径都能收尾 */
    public void cleanup(ChatSession session) {
        if (session == null) {
            return;
        }
        Persona persona = session.getPersona();
        if (persona == null) {
            stopPlayer(session);
            return;
        }
        persona.interrupt();
        persona.getConversation().flush();
    }

    /** 会话还没建起 Persona 时（如故障提示用默认音色播），播放器是单独建的 */
    private void stopPlayer(ChatSession session) {
        Player player = session.getPlayer();
        if (player != null) {
            try {
                player.stop();
            } catch (Exception e) {
                log.warn("停止播放器失败 - SessionId: {}", session.getSessionId(), e);
            }
        }
    }
}
