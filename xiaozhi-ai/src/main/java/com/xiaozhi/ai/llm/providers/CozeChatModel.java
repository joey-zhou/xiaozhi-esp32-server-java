package com.xiaozhi.ai.llm.providers;

import cn.hutool.core.bean.BeanUtil;
import com.coze.openapi.client.chat.*;
import com.coze.openapi.client.chat.model.*;
import com.coze.openapi.client.connversations.message.model.Message;
import com.coze.openapi.client.connversations.message.model.MessageType;
import com.coze.openapi.service.auth.Auth;
import com.coze.openapi.service.service.CozeAPI;
import com.xiaozhi.ai.llm.LlmCallFailedException;
import com.xiaozhi.utils.DateUtils;

import io.reactivex.Flowable;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Coze LLM服务实现
 */
@Slf4j
public class CozeChatModel implements ChatModel, AutoCloseable {

    private final CozeAPI coze;
    private final String botId;

    public static final String PROVIDER_NAME = "coze";


    /**
     * @param accessToken 每次请求取一次 access_token；实例缓存得比 token 有效期长，不能在构造时取定
     * @param model       扣子上的 botId
     */
    public CozeChatModel(Supplier<String> accessToken, String model) {

        // 使用endpoint或默认的Coze API地址
        String baseUrl = "https://api.coze.cn";

        // 初始化Coze API客户端
        this.coze = new CozeAPI.Builder()
                .baseURL(baseUrl)
                .auth(new SuppliedTokenAuth(accessToken))
                .readTimeout(60000) // 60秒超时
                .build();

        // 数据库coze相关的配置行，其字段里的appId已用作token的作用，configName字段实际作为coze 的botId。也相当于入参的model。
        this.botId = model;

        log.info("初始化Coze服务，botId: {}, baseUrl: {}", botId, baseUrl);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        var messages = prompt.getInstructions();
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("消息列表不能为空");
        }

        // 将消息格式转换为Coze API所需格式
        List<Message> cozeMessages = convertToCozeMessages(messages);

        String userId = resolveUserId(prompt);

        // 创建聊天请求
        CreateChatReq req = CreateChatReq.builder()
                .botID(botId)
                .userID(userId)
                .messages(cozeMessages)
                .build();

        long timeout = 10L;
        long start = System.nanoTime();

        // the developer can also set the timeout.
        try {
            ChatPoll chatPoll = coze.chat().createAndPoll(req, timeout);
            log.debug(chatPoll.toString());
            var message = chatPoll.getMessages().getLast();
            Map<String, Object> messageMetadata = Optional.ofNullable(message.getMetaData())
                    .map(metaData -> new HashMap<String, Object>(metaData))
                    .orElse(new HashMap<>());
            var assistantMessage = AssistantMessage.builder().content(message.getContent()).properties(messageMetadata).build();
            var generation = new Generation(assistantMessage,
                    ChatGenerationMetadata.builder().metadata(BeanUtil.beanToMap(chatPoll.getChat())).build());
            log.info("耗时：{}ms", DateUtils.elapsedMillis(start));
            return ChatResponse.builder().generations(List.of(generation)).build();
        } catch (Exception e) {
            throw new LlmCallFailedException("调用扣子失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        var messages = prompt.getInstructions();
        if (messages == null || messages.isEmpty()) {
            throw new IllegalArgumentException("消息列表不能为空");
        }

        // 将消息格式转换为Coze API所需格式
        List<Message> cozeMessages = convertToCozeMessages(messages);

        String userId = resolveUserId(prompt);
        // 创建聊天请求
        CreateChatReq req = CreateChatReq.builder()
                .botID(botId)
                .userID(userId)
                .messages(cozeMessages)
                .build();

        // 发送请求
        try {
            Flowable<ChatEvent> resp = coze.chat().stream(req);
            // 转换为 Reactor Flux
            Flux<ChatEvent> flux = Flux.from(resp);

            Flux<ChatResponse> chatResponse = flux
                    .filter(event -> event != null) // 过滤掉 null 事件
                    .map(event -> {
                        List<AssistantMessage.ToolCall> toolCalls = List.of();
                        String content = "";

                        if (ChatEventType.CONVERSATION_MESSAGE_DELTA.equals(event.getEvent())) {
                            Message message = event.getMessage();
                            content = Optional.ofNullable(message)
                                    .map(Message::getContent)
                                    .orElse("");
                        }

                        if (ChatEventType.CONVERSATION_CHAT_REQUIRES_ACTION.equals(event.getEvent())) {
                            List<ChatToolCall> toolCallList = event.getChat().getRequiredAction()
                                    .getSubmitToolOutputs().getToolCalls();

                            toolCalls = toolCallList
                                    .stream()
                                    .map(toolCall -> new AssistantMessage.ToolCall(
                                            toolCall.getID(),
                                            "function",
                                            toolCall.getFunction().getName(),
                                            toolCall.getFunction().getArguments()))
                                    .toList();
                        }

                        if (ChatEventType.CONVERSATION_CHAT_COMPLETED.equals(event.getEvent())) {
                            Message message = event.getMessage();
                            if (message != null && MessageType.FOLLOW_UP.equals(message.getType())) {
                                log.debug(message.getContent());
                            } else if (event.getChat() != null && event.getChat().getUsage() != null) {
                                log.debug("Coze token 用量: {}", event.getChat().getUsage().getTokenCount());
                            }
                        }

                        var message = event.getMessage();

                        Map<String, Object> messageMetadata = Optional.ofNullable(message)
                                .map(Message::getMetaData)
                                .map(metaData -> {
                                    Map<String, Object> result = new HashMap<>();
                                    if (metaData != null) {
                                        result.putAll(metaData);
                                    }
                                    return result;
                                })
                                .orElse(new HashMap<>());

                        var assistantMessage = AssistantMessage.builder().content(content).properties(messageMetadata).toolCalls(toolCalls).build();

                        Map<String, Object> chatMetadata = Optional.ofNullable(event.getChat())
                                .map(chat -> {
                                    Map<String, Object> beanMap = BeanUtil.beanToMap(chat);
                                    // 过滤掉 null 值
                                    return beanMap.entrySet().stream()
                                            .filter(entry -> entry.getValue() != null)
                                            .collect(Collectors.toMap(
                                                    Map.Entry::getKey,
                                                    Map.Entry::getValue));
                                })
                                .orElse(new HashMap<>());

                        ChatGenerationMetadata generationMetadata = ChatGenerationMetadata.builder()
                                .metadata(chatMetadata)
                                .build();

                        var generation = new Generation(assistantMessage, generationMetadata);
                        return new ChatResponse(List.of(generation));
                    });

            final ChatModelObservationContext observationContext = ChatModelObservationContext.builder()
                    .prompt(prompt)
                    .provider(PROVIDER_NAME)
                    .build();

            return new MessageAggregator().aggregate(chatResponse, observationContext::setResponse);
        } catch (Exception e) {
            log.error("创建流式请求时出错: {}", e.getMessage(), e);
            return Flux.error(e);
        }
    }

    /**
     * 释放 CozeAPI 持有的 OkHttp 线程池。只能在实例不再被复用时调用：
     * 线程池关闭后该实例的所有流式请求都会被拒绝。
     */
    @Override
    public void close() {
        coze.shutdownExecutor();
    }

    /** SDK 每发一次请求就调一次 token()，续期交给提供 token 的一方 */
    private static final class SuppliedTokenAuth extends Auth {

        private final Supplier<String> accessToken;

        SuppliedTokenAuth(Supplier<String> accessToken) {
            this.accessToken = accessToken;
        }

        @Override
        public String token() {
            return accessToken.get();
        }
    }

    /**
     * 从Prompt的ChatOptions中提取设备ID，生成确定性的用户ID。
     * 如果无法提取设备ID，则回退到基于UUID的用户ID。
     */
    private String resolveUserId(Prompt prompt) {
        if (prompt.getOptions() instanceof ToolCallingChatOptions toolCallingChatOptions) {
            Map<String, Object> toolContext = toolCallingChatOptions.getToolContext();
            if (toolContext != null) {
                Object deviceIdObj = toolContext.get("deviceId");
                if (deviceIdObj instanceof String deviceId && !deviceId.isBlank()) {
                    return "user_xz_" + deviceId.replace(":", "");
                }
            }
        }
        return "user_" + UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 将通用消息格式转换为Coze API所需的消息格式
     *
     * @param messages 通用格式的消息列表
     * @return Coze格式的消息列表
     */
    private List<Message> convertToCozeMessages(List<org.springframework.ai.chat.messages.Message> messages) {
        List<Message> cozeMessages = new ArrayList<>();

        for (org.springframework.ai.chat.messages.Message msg : messages) {
            Map<String, String> metadata = msg.getMetadata().entrySet()
                    .stream()
                    .filter(e -> e.getValue() != null)
                    .collect(Collectors.toMap(
                            Map.Entry::getKey,
                            e -> e.getValue().toString()));
            switch (msg.getMessageType()) {
                case USER:
                    cozeMessages.add(Message.buildUserQuestionText(msg.getText(), metadata));
                    break;
                case ASSISTANT:
                    cozeMessages.add(Message.buildAssistantAnswer(msg.getText(), metadata));
                    break;
                default:
                    // coze 系统提示默认不在这里设定，需要在 coze 中设定
            }
        }

        return cozeMessages;
    }

}