package com.xiaozhi.ai.llm;

import com.xiaozhi.ai.llm.providers.DifyChatModel;
import io.github.imfangs.dify.client.DifyChatClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** LLM 基础不变量：JSON 模式协商与回退、token 估算、Dify 失败透传 */
class LlmCoreTest {

    @Test
    void jsonModeSelectsProviderOptionsAndFallsBackOnlyOn4xx() {
        ChatModel openAi = OpenAiChatModel.builder()
                .openAiApi(OpenAiApi.builder().apiKey("test").build()).build();
        ChatOptions openAiOpts = JsonMode.options(openAi);
        assertThat(openAiOpts).isInstanceOf(OpenAiChatOptions.class);
        assertThat(((OpenAiChatOptions) openAiOpts).getResponseFormat().getType()).isEqualTo(ResponseFormat.Type.JSON_OBJECT);

        ChatModel ollama = OllamaChatModel.builder().ollamaApi(OllamaApi.builder().build()).build();
        ChatOptions ollamaOpts = JsonMode.options(ollama);
        assertThat(ollamaOpts).isInstanceOf(OllamaChatOptions.class);
        assertThat(((OllamaChatOptions) ollamaOpts).getFormat()).isEqualTo("json");

        List<ChatOptions> unknownSeen = new ArrayList<>();
        assertThat(JsonMode.call(mock(ChatModel.class), opts -> {
            unknownSeen.add(opts);
            return "{}";
        })).isEqualTo("{}");
        assertThat(unknownSeen).containsExactly((ChatOptions) null);

        List<ChatOptions> fallbackSeen = new ArrayList<>();
        assertThat(JsonMode.call(openAi, opts -> {
            fallbackSeen.add(opts);
            if (opts != null) {
                throw new NonTransientAiException("400 - response_format is not supported");
            }
            return "{}";
        })).isEqualTo("{}");
        assertThat(fallbackSeen).hasSize(2);
        assertThat(fallbackSeen.get(0)).isInstanceOf(OpenAiChatOptions.class);
        assertThat(fallbackSeen.get(1)).isNull();

        List<ChatOptions> otherSeen = new ArrayList<>();
        assertThatThrownBy(() -> JsonMode.call(openAi, opts -> {
            otherSeen.add(opts);
            throw new IllegalStateException("超时");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(otherSeen).hasSize(1);
    }

    @Test
    void tokenEstimatorCountsChineseTextOverheadAndToolPayloads() {
        assertThat(TokenEstimator.estimate((String) null)).isZero();
        assertThat(TokenEstimator.estimate("   ")).isZero();
        assertThat(TokenEstimator.estimate("我妹妹叫小红，她今年上高二，特别喜欢打羽毛球，周末经常约同学去体育馆。"))
                .isBetween(20, 30);

        UserMessage user = new UserMessage("你好");
        assertThat(TokenEstimator.estimate(user))
                .isEqualTo(TokenEstimator.PER_MESSAGE_OVERHEAD + TokenEstimator.estimate("你好"));

        AssistantMessage call = AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "getWeather",
                        "{\"city\":\"上海\",\"date\":\"明天\"}")))
                .build();
        ToolResponseMessage response = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse("call-1", "getWeather",
                        "上海明天多云转小雨，气温 18 到 24 度，东南风三级")))
                .build();
        assertThat(TokenEstimator.estimate(call)).isGreaterThan(TokenEstimator.PER_MESSAGE_OVERHEAD + 5);
        assertThat(TokenEstimator.estimate(response)).isGreaterThan(TokenEstimator.PER_MESSAGE_OVERHEAD + 10);
        assertThat(TokenEstimator.estimate(List.of(call, response)))
                .isEqualTo(TokenEstimator.estimate(call) + TokenEstimator.estimate(response));
    }

    @Test
    void difyChatModelPropagatesCallFailures() throws IOException {
        DifyChatModel model = new DifyChatModel("http://localhost:1", "key");
        DifyChatClient chatClient = mock(DifyChatClient.class);
        when(chatClient.sendChatMessage(any())).thenThrow(new IOException("connection refused"));
        ReflectionTestUtils.setField(model, "chatClient", chatClient);

        assertThatThrownBy(() -> model.call(new Prompt("你好")))
                .isInstanceOf(LlmCallFailedException.class)
                .hasMessageContaining("connection refused");
    }
}
