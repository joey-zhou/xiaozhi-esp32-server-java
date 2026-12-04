package com.xiaozhi.ai.probe;

import com.xiaozhi.ai.llm.factory.ChatModelFactory;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.stt.SttServiceFactory;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.ConfigProbeResultBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.http.HttpStatus;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.client.HttpClientErrorException;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 配置试拨不变量：临时负数 ID 隔离缓存、LLM/视觉/向量/STT 路由、协议白名单、脱敏报错与内嵌样本合法性 */
@ExtendWith(MockitoExtension.class)
class ConfigProbeTest {

    @Mock
    private ChatModelFactory chatModelFactory;
    @Mock
    private SttServiceFactory sttServiceFactory;
    @Mock
    private ProviderTokenClient tokenClient;
    @Mock
    private SttService sttService;
    @Mock
    private ChatModel chatModel;
    @Mock
    private EmbeddingModel embeddingModel;

    @InjectMocks
    private ConfigProbe configProbe;

    @Test
    void sttProbeUsesUniqueNegativeIdsEvictsCachesAndMapsFailures() {
        when(sttServiceFactory.createTransientSttService(any(ConfigBO.class))).thenReturn(sttService);
        when(sttService.stream(any()))
                .thenReturn(SttResult.textOnly("你好"))
                .thenReturn(SttResult.textOnly("你好"))
                .thenReturn(SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR))
                .thenReturn(SttResult.textOnly(""));

        ConfigBO first = sttConfig();
        ConfigBO second = sttConfig();
        ConfigProbeResultBO ok = configProbe.probe(first);
        configProbe.probe(second);

        assertThat(ok.success()).isTrue();
        assertThat(ok.message()).contains("你好");
        assertThat(first.getConfigId()).isNegative();
        assertThat(second.getConfigId()).isNegative().isNotEqualTo(first.getConfigId());
        verify(sttServiceFactory).removeCache(first.getConfigId());
        verify(tokenClient).removeCache(first.getConfigId());

        ArgumentCaptor<Flux<byte[]>> audioCaptor = ArgumentCaptor.captor();
        verify(sttService, times(2)).stream(audioCaptor.capture());
        assertThat(audioCaptor.getAllValues().getFirst().blockFirst()).isEqualTo(ConfigProbe.speechFrames().getFirst());

        assertThat(configProbe.probe(sttConfig()).message()).contains("密钥");
        assertThat(configProbe.probe(sttConfig()).message()).contains("没有识别出文本");

        when(sttServiceFactory.createTransientSttService(any(ConfigBO.class))).thenReturn(null);
        ConfigProbeResultBO nullSvc = configProbe.probe(sttConfig());
        assertThat(nullSvc.success()).isFalse();
        assertThat(nullSvc.message()).isEqualTo("连接测试失败，详情见服务端日志");
        verify(sttServiceFactory, atLeastOnce()).removeCache(anyInt());
    }

    @Test
    void llmVisionEmbeddingAndRejectionRulesWork() {
        ConfigProbeResultBO badScheme = configProbe.probe(llmConfig("chat").setApiUrl("file:///etc/passwd"));
        assertThat(badScheme.success()).isFalse();
        assertThat(badScheme.message()).isEqualTo("接口地址只支持 http/https/ws/wss");
        assertThat(configProbe.probe(new ConfigBO().setConfigId(7).setConfigType("tts")).message())
                .isEqualTo("暂不支持测试该类型配置");
        verifyNoInteractions(chatModelFactory, sttServiceFactory);

        when(chatModelFactory.createChatModel(any(ConfigBO.class), any(RoleBO.class))).thenReturn(chatModel);
        when(chatModel.call(any(Prompt.class)))
                .thenReturn(reply("红色的圆"))
                .thenReturn(reply("你好"))
                .thenReturn(new ChatResponse(List.of()))
                .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED, "Unauthorized",
                        "{\"error\":{\"message\":\"invalid key sk-secret\"}}".getBytes(StandardCharsets.UTF_8),
                        StandardCharsets.UTF_8));

        assertThat(configProbe.probe(llmConfig("vision")).success()).isTrue();
        assertThat(configProbe.probe(llmConfig("chat")).success()).isTrue();
        ArgumentCaptor<Prompt> prompts = ArgumentCaptor.captor();
        verify(chatModel, times(2)).call(prompts.capture());
        UserMessage visionMsg = (UserMessage) prompts.getAllValues().get(0).getInstructions().getFirst();
        assertThat(visionMsg.getMedia()).singleElement().satisfies(m -> {
            assertThat(m.getMimeType()).isEqualTo(MimeTypeUtils.IMAGE_PNG);
            assertThat(m.getDataAsByteArray()).isEqualTo(ConfigProbe.imagePng());
        });
        assertThat(((UserMessage) prompts.getAllValues().get(1).getInstructions().getFirst()).getMedia()).isEmpty();

        assertThat(configProbe.probe(llmConfig("chat")).message()).contains("模型未返回有效结果");
        ConfigProbeResultBO unauth = configProbe.probe(llmConfig("chat"));
        assertThat(unauth.message()).contains("401").doesNotContain("sk-secret");

        when(chatModelFactory.getEmbeddingModel(any(ConfigBO.class))).thenReturn(embeddingModel);
        when(embeddingModel.embed("测试")).thenReturn(new float[]{0.1f, 0.2f, 0.3f});
        assertThat(configProbe.probe(llmConfig("embedding")).message()).contains("3");
    }

    @Test
    void embeddedSpeechAndImageSamplesAreValidAndCopiedFreshly() {
        List<byte[]> first = ConfigProbe.speechFrames();
        assertThat(first).hasSizeGreaterThan(3);
        assertThat(first.getFirst()).containsOnly((byte) 0);
        assertThat(first.getLast()).containsOnly((byte) 0);
        int peak = 0;
        for (byte[] frame : first) {
            assertThat(frame.length).isBetween(2, 1920);
            assertThat(frame.length % 2).isZero();
            for (int i = 0; i + 1 < frame.length; i += 2) {
                peak = Math.max(peak, Math.abs((short) ((frame[i] & 0xFF) | (frame[i + 1] << 8))));
            }
        }
        assertThat(peak).isBetween(16000, 32767);

        byte[] orig = Arrays.copyOf(first.get(2), first.get(2).length);
        Arrays.fill(first.get(2), (byte) 0);
        assertThat(ConfigProbe.speechFrames().get(2)).containsExactly(orig);
        assertThat(ConfigProbe.imagePng()).startsWith(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
    }

    private static ConfigBO sttConfig() {
        return new ConfigBO().setConfigId(7).setConfigType("stt").setProvider("aliyun-nls");
    }

    private static ConfigBO llmConfig(String modelType) {
        return new ConfigBO().setConfigId(7).setConfigType("llm").setModelType(modelType)
                .setProvider("openai").setApiKey("form-key");
    }

    private static ChatResponse reply(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }
}
