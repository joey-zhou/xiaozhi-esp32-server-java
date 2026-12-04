package com.xiaozhi.ai.llm.service;

import com.xiaozhi.ai.llm.service.AddresseeClassifier.Verdict;
import com.xiaozhi.ai.tool.ToolCallActivityRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** ModelTimeoutPolicy 超时与工具顺延不变量，以及 AddresseeClassifier JSON 判定与容错 */
class ModelStreamAndAddresseeTest {

    private static final Duration LIMIT = Duration.ofMillis(120);
    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String KEY = ToolCallActivityRegistry.key("web:9", 1L);

    private final AddresseeClassifier classifier = new AddresseeClassifier();

    @Test
    void timeoutPolicyHandlesFirstTokenSilenceSteadyOutputAndToolActivity() {
        ToolCallActivityRegistry activity = new ToolCallActivityRegistry();
        ModelTimeoutPolicy policy = new ModelTimeoutPolicy(LIMIT, LIMIT, activity);

        assertThatThrownBy(() -> policy.guard(Flux.never(), KEY).blockLast(WAIT))
                .hasCauseInstanceOf(TimeoutException.class);

        List<String> seen = new CopyOnWriteArrayList<>();
        assertThatThrownBy(() -> policy.guard(Flux.concat(Flux.just("从前"), Flux.never()), KEY)
                .doOnNext(seen::add).blockLast(WAIT))
                .hasCauseInstanceOf(TimeoutException.class);
        assertThat(seen).containsExactly("从前");

        Flux<String> steady = Flux.just("一", "二", "三", "四").delayElements(LIMIT.dividedBy(2));
        assertThat(policy.guard(steady, KEY).collectList().block(WAIT)).containsExactly("一", "二", "三", "四");

        Flux<String> toolThenAnswer = Mono.fromRunnable(() -> activity.begin(KEY))
                .then(Mono.delay(LIMIT.multipliedBy(3)))
                .doOnNext(tick -> activity.end(KEY))
                .thenMany(Flux.just("查好了"));
        assertThat(policy.guard(toolThenAnswer, KEY).collectList().block(WAIT)).containsExactly("查好了");
    }

    @Test
    void addresseeClassifierParsesVerdictsTrimsHistoryAndFailsSafe() {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class)))
                .thenReturn(reply("{\"directed\": false}"))
                .thenReturn(reply("{\"directed\": true}"))
                .thenReturn(reply("{\"verdict\": \"no\"}"))
                .thenReturn(reply("false"))
                .thenThrow(new IllegalStateException("上游 500"));

        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "对，他逻辑有问题")).isEqualTo(Verdict.NOT_DIRECTED);
        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "换一个故事")).isEqualTo(Verdict.DIRECTED);
        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "随便")).isEqualTo(Verdict.UNKNOWN);
        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "随便")).isEqualTo(Verdict.UNKNOWN);
        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "随便")).isEqualTo(Verdict.UNKNOWN);

        ChatModel untouched = mock(ChatModel.class);
        assertThat(classifier.judge(null, List.of(), List.of(), "有话说")).isEqualTo(Verdict.UNKNOWN);
        assertThat(classifier.judge(untouched, List.of(), List.of(), " ")).isEqualTo(Verdict.UNKNOWN);
        verifyNoInteractions(untouched);

        ChatModel capModel = mock(ChatModel.class);
        when(capModel.call(any(Prompt.class))).thenReturn(reply("{\"directed\": true}"));
        List<Message> history = new ArrayList<>();
        history.add(new SystemMessage("系统提示不进判定"));
        for (int i = 1; i <= 4; i++) {
            history.add(new UserMessage("用户第" + i + "句"));
            history.add(new AssistantMessage("助手第" + i + "句"));
        }
        classifier.judge(capModel, history, List.of("从前有座山。"), "换一个故事");
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(capModel).call(prompt.capture());
        String rendered = prompt.getValue().getContents();
        assertThat(rendered).doesNotContain("系统提示不进判定", "用户第1句", "用户第2句")
                .contains("助手第2句", "用户第4句", "助手第4句", "从前有座山。", "换一个故事");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "```json\n{\"directed\": false}\n```",
            "好的，判定结果如下：{\"directed\": false}",
            "{\"directed\": false}\n这句话明显是对旁人说的。",
            "<think>用户在跟别人说话</think>\n{\"directed\": false}",
            "{\"directed\": false"})
    void addresseeClassifierRecoversSloppyJsonOutputs(String output) {
        ChatModel model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(reply(output));

        assertThat(classifier.judge(model, List.of(), List.of("从前有座山。"), "对，他逻辑有问题"))
                .isEqualTo(Verdict.NOT_DIRECTED);
    }

    @Test
    void addresseeClassifierTimesOutSlowModelToUnknown() {
        CountDownLatch block = new CountDownLatch(1);
        ChatModel slow = mock(ChatModel.class);
        when(slow.call(any(Prompt.class))).thenAnswer(inv -> {
            block.await(5, TimeUnit.SECONDS);
            return reply("{\"directed\": false}");
        });
        try {
            assertThat(classifier.judge(slow, List.of(), List.of("从前有座山。"), "随便")).isEqualTo(Verdict.UNKNOWN);
        } finally {
            block.countDown();
        }
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
