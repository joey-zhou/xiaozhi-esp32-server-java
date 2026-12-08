package com.xiaozhi.dialogue.llm.factory;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.memory.ConversationFactory;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.playback.OpusRecorder;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ScheduledPlayer;
import com.xiaozhi.dialogue.playback.Synthesizer;
import com.xiaozhi.dialogue.playback.SynthesizerFactory;
import com.xiaozhi.dialogue.runtime.DialogueContext;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.stt.SttServiceFactory;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.ai.tool.ToolRegistrationService;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.ai.llm.service.ModelTimeoutPolicy;
import com.xiaozhi.dialogue.adapter.ChatSessionToolAdapter;
import com.xiaozhi.dialogue.llm.handler.DialogueListener;
import com.xiaozhi.message.service.MessageService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import jakarta.annotation.Resource;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.util.Assert;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
/**
 * 会话装配工厂：Persona、播放器、工具持有者只在这里建，同一会话只建一次；
 * Persona 也只从这里摘下，会话关闭时的收尾在 PersonaCleanup。
 */
@Slf4j
@Component
public class PersonaFactory {
    @Resource
    private MessageService chatMessageService;
    @Resource
    private ChatModelFactory chatModelFactory;
    @Resource
    private ToolRegistrationService toolRegistrationService;
    @Resource
    private TtsServiceFactory ttsFactory;
    @Resource
    private SttServiceFactory sttFactory;
    @Resource
    private ConversationFactory conversationFactory;
    @Resource
    private RoleService roleService;
    @Resource
    private MessageSender sessionMessageService;
    @Resource
    private SessionManager sessionManager;
    @Resource
    private AecService aecService;

    @Resource
    private DialogueListener dialogueListener;
    @Resource
    private StorageServiceFactory storageServiceFactory;
    @Resource
    private RuntimePathConfig runtimePathConfig;
    @Resource
    private ModelTimeoutPolicy modelTimeoutPolicy;
    @Resource
    private FaultNotifier faultNotifier;
    @Resource
    private ToolsGlobalRegistry toolsGlobalRegistry;

    /**
     * 会话的 Persona，没有就按给定的设备与角色建一个。
     * ToolCallbacks 由 Persona.chatStream() 每轮通过 session.getToolsSessionHolder().getAllFunction() 动态获取，
     * 支持MCP/IoT工具运行时注册；本工厂不再持有快照。
     */
    public Persona buildPersona(ChatSession session, DeviceBO device, RoleBO role) {
        Assert.notNull(device, "device cannot be null");
        Assert.notNull(role, "role cannot be null");
        return session.getDialogueContext().ensurePersona(() -> assemble(session, device, role));
    }

    /**
     * 会话的 Persona，没有就按会话上的设备与它绑定的角色建一个。发起一轮回复的入口都经这里取，
     * 摘下之后的下一句也由这里按新配置重建
     */
    public Persona buildPersona(ChatSession session) {
        DialogueContext context = session.getDialogueContext();
        Persona current = context.getPersona();
        if (current != null) {
            return current;
        }
        return context.ensurePersona(() -> {
            // 在锁里读设备：刚换过角色时拿到的是刷新后的快照
            DeviceBO device = session.getDevice();
            Assert.notNull(device, "device cannot be null");
            RoleBO role = roleService.getBO(device.getRoleId());
            Assert.notNull(role, "role cannot be null");
            return assemble(session, device, role);
        });
    }

    private Persona assemble(ChatSession session, DeviceBO device, RoleBO role) {
        session.applyRolePolicy(role);
        session.getDialogueContext().ensureToolsSessionHolder(
                () -> new ToolsSessionHolder(session.getSessionId(), device, toolsGlobalRegistry));

        // 下面装配 Persona 的任何一步失败，故障提示都要靠播放器说出来
        Player player = playerOf(session);
        // 初始化Conversation(相当于角色的记忆）
        String ownerId = device.getDeviceId();
        Integer userId = device.getUserId();
        Conversation conversation = conversationFactory.initConversation(ownerId, userId, role, session.getSessionId());

        // 获取STT服务
        SttService sttService = sttFactory.getSttService(role);

        // 初始化语音合成器
        Synthesizer synthesizer = initSynthesizer(session, player, role);

        //处理工具注册（系统工具 + 设备MCP）
        toolRegistrationService.register(new ChatSessionToolAdapter(session, sessionMessageService));

        // 获取ChatModel
        ChatModel chatModel = chatModelFactory.getChatModel(role);

        return Persona.builder()
                .sessionManager(sessionManager)
                .sessionId(session.getSessionId())
                .conversation(conversation)
                .sttService(sttService)
                .sttHotwords(Hotword.parse(role.getSttHotwords()))
                .chatModel(chatModel)
                .modelTimeouts(modelTimeoutPolicy)
                .faultNotifier(faultNotifier)
                .synthesizer(synthesizer)
                .player(player)
                .listener(dialogueListener)
                .build();
    }

    /**
     * 会话的播放器，没有就建一个。播放器可以先于 Persona 存在，也可以看作角色的嘴巴：
     * 开播前就到的打断、Persona 装配失败时的故障提示都要用它
     */
    public Player playerOf(ChatSession session) {
        DialogueContext context = session.getDialogueContext();
        return context.ensurePlayer(() -> {
            Player created = new ScheduledPlayer(session, sessionMessageService);
            created.setOpusRecorder(new OpusRecorder(session, chatMessageService, aecService, storageServiceFactory,
                    runtimePathConfig));
            return created;
        });
    }

    /**
     * 设备换了角色：先刷新会话上的设备快照，再摘下旧 Persona，下一句按新角色建。
     * 旧角色的对话到此结束，剩下的压成摘要；在途的一轮照常在旧 Persona 上说完
     */
    public void switchRole(ChatSession session) {
        DeviceBO device = sessionManager.refreshDevice(session);
        RoleBO role = device == null ? null : roleService.getBO(device.getRoleId());
        if (role != null) {
            session.applyRolePolicy(role);
        }
        Persona retired = session.getDialogueContext().takePersona();
        if (retired != null) {
            retired.getConversation().flush();
        }
    }

    /**
     * 角色属性变了（音色、模型、提示词等）：只摘引用，下一句按新配置重建，历史从库里接着加载。
     * 角色已删时 role 为 null，照样摘
     */
    public void reloadRole(ChatSession session, RoleBO role) {
        if (role != null) {
            session.applyRolePolicy(role);
        }
        session.getDialogueContext().takePersona();
    }

    /**
     * 记忆被删：摘下 Persona 并丢掉它手里的记忆快照。不 flush，否则会把带着已删内容的上下文再压成摘要写回去
     */
    public void forgetMemory(ChatSession session) {
        Persona retired = session.getDialogueContext().takePersona();
        if (retired != null) {
            retired.getConversation().discard();
        }
    }

    /**
     * LLM 配置变更：摘下引用该配置（role.modelId）的 Persona，下一句按新配置重建
     */
    public void clearPersonasByModelId(Integer configId) {
        int count = 0;
        for (ChatSession session : sessionManager.getAllSessions()) {
            DeviceBO device = session.getDevice();
            if (device == null || device.getRoleId() == null) {
                continue;
            }
            RoleBO role = roleService.getBO(device.getRoleId());
            if (role != null && configId.equals(role.getModelId())
                    && session.getDialogueContext().takePersona() != null) {
                count++;
            }
        }
        if (count > 0) {
            log.info("LLM 配置变更，已摘下 {} 个 Persona（configId: {}）", count, configId);
        }
    }

    /**
     * 初始化对话状态
     */
    public Synthesizer initSynthesizer(ChatSession session, Player player, RoleBO role) {
        TtsService ttsService = ttsFactory.getTtsService(role);
        // 角色的音色说不出来时改用默认音色；角色本来就用默认音色时没有另一个可换，别让同一个服务失败两次
        TtsService fallbackTts = ttsFactory.getDefaultTtsService();
        return SynthesizerFactory.create(session, ttsService, player,
                fallbackTts == ttsService ? null : fallbackTts);
    }
}
