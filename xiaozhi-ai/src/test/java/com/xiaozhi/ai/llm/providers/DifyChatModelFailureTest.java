package com.xiaozhi.ai.llm.providers;

import com.xiaozhi.ai.llm.LlmCallFailedException;
import io.github.imfangs.dify.client.DifyChatClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 调用失败要抛出来，不能拿一个空结果冒充「模型没说话」 */
class DifyChatModelFailureTest {

    @Test
    void aFailedCallIsThrownNotSwallowed() throws IOException {
        DifyChatModel model = new DifyChatModel("http://localhost:1", "key");
        DifyChatClient chatClient = mock(DifyChatClient.class);
        when(chatClient.sendChatMessage(any())).thenThrow(new IOException("connection refused"));
        ReflectionTestUtils.setField(model, "chatClient", chatClient);

        assertThatThrownBy(() -> model.call(new Prompt("你好")))
                .isInstanceOf(LlmCallFailedException.class)
                .hasMessageContaining("connection refused");
    }
}
