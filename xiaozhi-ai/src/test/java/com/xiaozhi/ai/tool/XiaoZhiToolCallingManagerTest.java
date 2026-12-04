package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** XiaoZhiToolCallingManager 活动登记回收与单轮递归深度上限不变量 */
class XiaoZhiToolCallingManagerTest {

    private static final String TOOL_NAME = "lookup_tool";
    private static final Duration LIMIT = Duration.ofHours(1);

    private final ToolCallActivityRegistry activity = new ToolCallActivityRegistry();
    private final XiaoZhiToolCallingManager manager = XiaoZhiToolCallingManager.builder()
            .toolCallActivity(activity)
            .build();

    @Test
    void activityIsRegisteredDuringExecutionAndReleasedOnSuccessOrFailure() {
        String key = ToolCallActivityRegistry.key("device-a", 42L);
        AtomicReference<Duration> seenDuring = new AtomicReference<>();

        manager.executeToolCalls(activityPrompt(callback(() -> {
            seenDuring.set(activity.remainingQuiet(key, LIMIT));
            return "查到了";
        })), callResponse());
        assertThat(seenDuring.get()).isEqualTo(LIMIT);
        assertThat(endedWithin(key, Duration.ofSeconds(2))).isTrue();

        manager.executeToolCalls(activityPrompt(callback(() -> {
            throw new IllegalStateException("设备没回应");
        })), callResponse());
        assertThat(endedWithin(key, Duration.ofSeconds(2))).isTrue();
    }

    @Test
    void depthLimitClearsToolsAtSixthRoundWithoutCountingPreviousTurns() {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(callback(() -> "调用超时")))
                .build();
        List<Message> history = new ArrayList<>();
        for (int prev = 1; prev <= 6; prev++) {
            history.add(new UserMessage("之前的问题"));
            history.add(toolCallMsg());
            history.add(ToolResponseMessage.builder()
                    .responses(List.of(new ToolResponseMessage.ToolResponse("call-1", TOOL_NAME, "ok"))).build());
        }
        history.add(new UserMessage("本轮问题"));

        for (int round = 1; round <= 5; round++) {
            history = manager.executeToolCalls(new Prompt(history, options), callResponse()).conversationHistory();
        }
        assertThat(options.getToolCallbacks()).hasSize(1);
        assertThat(history.getLast()).isInstanceOf(ToolResponseMessage.class);

        history = manager.executeToolCalls(new Prompt(history, options), callResponse()).conversationHistory();
        assertThat(options.getToolCallbacks()).isEmpty();
        assertThat(options.getToolNames()).isEmpty();
        assertThat(history.get(history.size() - 2)).isInstanceOf(ToolResponseMessage.class);
        assertThat(history.getLast()).isInstanceOfSatisfying(SystemMessage.class,
                msg -> assertThat(msg.getText()).isEqualTo(XiaoZhiToolCallingManager.TOOL_DEPTH_LIMIT_INSTRUCTION));
    }

    private boolean endedWithin(String key, Duration deadline) {
        long start = System.nanoTime();
        while (System.nanoTime() - start < deadline.toNanos()) {
            if (activity.remainingQuiet(key, LIMIT).compareTo(LIMIT) < 0) {
                return true;
            }
            Thread.onSpinWait();
        }
        return false;
    }

    private static Prompt activityPrompt(ToolCallback tool) {
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(List.of(tool))
                .toolContext(Map.of(ToolSession.CONTEXT_OWNER_ID, "device-a", ToolSession.CONTEXT_TURN_ID, 42L))
                .build();
        return new Prompt(List.of(new UserMessage("查一下")), options);
    }

    private static ToolCallback callback(Supplier<String> body) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return DefaultToolDefinition.builder()
                        .name(TOOL_NAME).description("测试工具")
                        .inputSchema("{\"type\":\"object\",\"properties\":{}}").build();
            }

            @Override
            public String call(String toolInput) {
                return body.get();
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return call(toolInput);
            }
        };
    }

    private static ChatResponse callResponse() {
        return ChatResponse.builder().generations(List.of(new Generation(toolCallMsg()))).build();
    }

    private static AssistantMessage toolCallMsg() {
        return AssistantMessage.builder().content("").properties(Map.of())
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", TOOL_NAME, "{}"))).build();
    }
}
