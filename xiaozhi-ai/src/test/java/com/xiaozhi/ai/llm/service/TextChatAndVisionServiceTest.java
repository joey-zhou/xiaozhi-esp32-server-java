package com.xiaozhi.ai.llm.service;

import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.ai.llm.memory.ChatMemory;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.memory.ConversationFactory;
import com.xiaozhi.ai.llm.memory.MessageTimeMetadata;
import com.xiaozhi.ai.llm.memory.ToolChainPair;
import com.xiaozhi.ai.tool.ToolCallActivityRegistry;
import com.xiaozhi.common.model.ChatToken;
import com.xiaozhi.common.model.bo.ChatImageBO;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.role.service.RoleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 文本聊天流式收尾/图文路由/错误描述与 VisionService 视觉模型路由不变量 */
@ExtendWith(MockitoExtension.class)
class TextChatAndVisionServiceTest {

    @Mock
    private ChatModelFactory chatModelFactory;
    @Mock
    private ConversationFactory conversationFactory;
    @Mock
    private ChatModel chatModel;
    @Mock
    private VisionService visionService;

    @Spy
    private ModelTimeoutPolicy modelTimeoutPolicy =
            new ModelTimeoutPolicy(Duration.ofSeconds(30), Duration.ofSeconds(90), new ToolCallActivityRegistry());

    @InjectMocks
    private TextChatService textChatService;

    private final RoleBO role = new RoleBO();

    @BeforeEach
    void setUp() {
        role.setRoleId(1);
        role.setRoleDesc("测试角色");
    }

    @Test
    void completedTurnSavesContentTimeAndUsageWhileReasoningIsExcluded() {
        Conversation conv = openConversation();
        ChatResponse last = ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("好"))))
                .metadata(ChatResponseMetadata.builder().usage(new DefaultUsage(1200, 20)).build())
                .build();
        when(chatModelFactory.getChatModel(role)).thenReturn(chatModel);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(chunk("先想想", "你"), last));

        List<TextChatService.CompletedTurn> turns = new ArrayList<>();
        List<ChatToken> tokens = textChatService
                .streamTurn(conv, role, "在吗", List.of(), LocalDateTime.now(), turns::add)
                .collectList().block();

        assertThat(tokens).containsExactly(ChatToken.thinking("先想想"), ChatToken.content("你"), ChatToken.content("好"));
        assertThat(turns).singleElement().satisfies(t -> assertThat(t.reply()).isEqualTo("你好"));
        assertThat(conv.rawMessages()).hasSize(2);
        Message assistant = conv.rawMessages().get(1);
        assertThat(MessageTimeMetadata.getTimeMillis(assistant))
                .isEqualTo(turns.getFirst().assistantCreatedAt().atZone(ZoneId.systemDefault()).toInstant());
        assertThat(((Usage) assistant.getMetadata().get(ChatMemory.USAGE_KEY)).getPromptTokens()).isEqualTo(1200);

        List<ChatToken> filtered = TextChatService.toChatTokens(Flux.just(
                new ChatResponse(List.of()), new ChatResponse(List.of(new Generation(null))),
                chunk("思考", "回答"), content(""))).collectList().block();
        assertThat(filtered).containsExactly(ChatToken.thinking("思考"), ChatToken.content("回答"));
    }

    @Test
    void imageRoutingSupportsDirectVisionAndFallbackVisionService() {
        ChatImageBO photo = new ChatImageBO("image/png", new byte[]{1, 2, 3});
        Conversation directConv = openConversation();
        when(chatModelFactory.resolveConfig(role)).thenReturn(new ConfigBO().setImageInput(true));
        when(chatModelFactory.getChatModel(role)).thenReturn(chatModel);
        when(chatModel.stream(any(Prompt.class))).thenAnswer(inv -> {
            UserMessage asked = (UserMessage) inv.<Prompt>getArgument(0).getInstructions().getLast();
            assertThat(asked.getMedia()).singleElement()
                    .satisfies(m -> assertThat(m.getMimeType().toString()).isEqualTo("image/png"));
            return Flux.just(content("是月季"));
        });
        List<TextChatService.CompletedTurn> directTurns = new ArrayList<>();
        assertThat(textChatService.streamTurn(directConv, role, "这是什么花", List.of(photo), LocalDateTime.now(), directTurns::add)
                .collectList().block()).containsExactly(ChatToken.content("是月季"));
        verify(visionService, never()).describe(any(), any());
        assertThat(((UserMessage) directConv.rawMessages().getFirst()).getMedia()).isEmpty();

        Conversation fallbackConv = openConversation();
        when(chatModelFactory.resolveConfig(role)).thenReturn(new ConfigBO());
        when(visionService.describe(eq(List.of(photo)), contains("这是什么花"))).thenReturn("一朵红色的月季");
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(content("是月季")));
        List<TextChatService.CompletedTurn> fallbackTurns = new ArrayList<>();
        assertThat(textChatService.streamTurn(fallbackConv, role, "这是什么花", List.of(photo), LocalDateTime.now(), fallbackTurns::add)
                .collectList().block()).containsExactly(ChatToken.activity(ChatToken.ACTIVITY_VISION), ChatToken.content("是月季"));
        ToolChainPair pair = fallbackTurns.getFirst().toolChains().getFirst();
        assertThat(pair.toolResponseMessage().getResponses().getFirst().responseData()).isEqualTo("一朵红色的月季");
        assertThat(fallbackConv.rawMessages()).hasSize(4);

        Conversation failedVisionConv = openConversation();
        when(visionService.describe(any(), any())).thenThrow(new IllegalStateException("没有可用的视觉模型"));
        List<ChatToken> failTokens = textChatService
                .streamTurn(failedVisionConv, role, "这是什么花", List.of(photo), LocalDateTime.now(), t -> { })
                .collectList().block();
        assertThat(failTokens).containsExactly(ChatToken.activity(ChatToken.ACTIVITY_VISION), ChatToken.error("没有可用的视觉模型"));
        assertThat(failedVisionConv.rawMessages()).isEmpty();
    }

    @Test
    void errorEmptyCancelAndTimeoutDropOrphanUserMessageAndDescribeFailure() {
        when(chatModelFactory.getChatModel(role)).thenReturn(chatModel);

        Conversation errConv = openConversation();
        byte[] body = "{\"error\":\"invalid api key\"}".getBytes(StandardCharsets.UTF_8);
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.error(
                WebClientResponseException.create(401, "Unauthorized", HttpHeaders.EMPTY, body, StandardCharsets.UTF_8)));
        List<TextChatService.CompletedTurn> turns = new ArrayList<>();
        assertThat(textChatService.streamTurn(errConv, role, "在吗", List.of(), LocalDateTime.now(), turns::add).collectList().block())
                .containsExactly(ChatToken.error("HTTP 401 {\"error\":\"invalid api key\"}"));
        assertThat(errConv.rawMessages()).isEmpty();

        Conversation partialConv = openConversation();
        when(chatModel.stream(any(Prompt.class)))
                .thenReturn(Flux.just(content("一半")).concatWith(Flux.error(new IllegalStateException("连接中断"))));
        assertThat(textChatService.streamTurn(partialConv, role, "在吗", List.of(), LocalDateTime.now(), turns::add).collectList().block())
                .containsExactly(ChatToken.content("一半"), ChatToken.error("连接中断"));
        assertThat(partialConv.rawMessages()).isEmpty();

        Conversation emptyConv = openConversation();
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(content("")));
        assertThat(textChatService.streamTurn(emptyConv, role, "在吗", List.of(), LocalDateTime.now(), turns::add).collectList().block()).isEmpty();
        assertThat(emptyConv.rawMessages()).isEmpty();

        Conversation cancelConv = openConversation();
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.just(content("第一段"), content("第二段")));
        assertThat(textChatService.streamTurn(cancelConv, role, "在吗", List.of(), LocalDateTime.now(), turns::add)
                .take(1).collectList().block()).containsExactly(ChatToken.content("第一段"));
        assertThat(cancelConv.rawMessages()).isEmpty();
        assertThat(turns).isEmpty();

        ReflectionTestUtils.setField(textChatService, "modelTimeoutPolicy",
                new ModelTimeoutPolicy(Duration.ofMillis(100), Duration.ofMillis(100), new ToolCallActivityRegistry()));
        Conversation timeoutConv = openConversation();
        when(chatModel.stream(any(Prompt.class))).thenReturn(Flux.never());
        assertThat(textChatService.streamTurn(timeoutConv, role, "在吗", List.of(), LocalDateTime.now(), turns::add)
                .collectList().block(Duration.ofSeconds(5)))
                .containsExactly(ChatToken.error("模型长时间没有响应，请稍后再试"));
        assertThat(timeoutConv.rawMessages()).isEmpty();

        HttpClientErrorException restErr = HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders.EMPTY,
                "rate limited".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        assertThat(TextChatService.describeFailure(new RuntimeException("调用失败", restErr))).isEqualTo("HTTP 429 rate limited");
        assertThat(TextChatService.describeFailure(new RuntimeException("外层", new IllegalStateException("连接超时")))).isEqualTo("连接超时");
        assertThat(TextChatService.describeFailure(new IllegalStateException("x".repeat(2000)))).hasSize(501).endsWith("…");
    }

    @Test
    void visionServiceRoutesToRoleModelOrDefaultVisionModel() {
        ChatModelFactory factory = mock(ChatModelFactory.class);
        DeviceService deviceService = mock(DeviceService.class);
        RoleService roleService = mock(RoleService.class);
        ChatModel roleModel = mock(ChatModel.class);
        ChatModel defaultVision = mock(ChatModel.class);
        VisionService svc = new VisionService();
        ReflectionTestUtils.setField(svc, "chatModelFactory", factory);
        ReflectionTestUtils.setField(svc, "deviceService", deviceService);
        ReflectionTestUtils.setField(svc, "roleService", roleService);

        DeviceBO device = new DeviceBO();
        device.setRoleId(3);
        RoleBO r = new RoleBO();
        r.setRoleId(3);
        when(deviceService.getBO("d1")).thenReturn(device);
        when(roleService.getBO(3)).thenReturn(r);
        ChatImageBO photo = new ChatImageBO("image/jpeg", new byte[]{1});

        when(factory.resolveConfig(r)).thenReturn(new ConfigBO().setImageInput(true));
        when(factory.getChatModel(r)).thenReturn(roleModel);
        when(roleModel.call(any(Prompt.class))).thenReturn(content("一只猫"));
        assertThat(svc.recognize("d1", photo, "这是什么")).isEqualTo("一只猫");

        when(factory.resolveConfig(r)).thenReturn(new ConfigBO().setImageInput(false));
        when(factory.getVisionModel()).thenReturn(defaultVision);
        when(defaultVision.call(any(Prompt.class))).thenReturn(content("一只狗"));
        assertThat(svc.recognize("d1", photo, "这是什么")).isEqualTo("一只狗");
        assertThat(svc.recognize("ghost", photo, "这是什么")).isEqualTo("一只狗");
    }

    private Conversation openConversation() {
        when(conversationFactory.initSessionConversation("web:9", 9, role, "session-1"))
                .thenReturn(Conversation.of("web:9", 1, "session-1", "测试角色", 9));
        return textChatService.openConversation("web:9", 9, role, "session-1");
    }

    private static ChatResponse content(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static ChatResponse chunk(String reasoning, String text) {
        return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                .content(text).properties(Map.of("reasoningContent", reasoning)).build())));
    }
}
