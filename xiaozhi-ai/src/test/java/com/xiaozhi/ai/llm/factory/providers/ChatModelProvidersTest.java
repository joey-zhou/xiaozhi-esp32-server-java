package com.xiaozhi.ai.llm.factory.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaozhi.ai.llm.providers.CozeChatModel;
import com.xiaozhi.ai.llm.providers.DifyChatModel;
import com.xiaozhi.ai.llm.providers.XingChenChatModel;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import com.xiaozhi.config.service.impl.ConfigServiceImpl;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 平台凭据路由（Dify/XingChen/Coze）、Coze 按次取 Token 及火山引擎思考选项差异 */
class ChatModelProvidersTest {

    private static final int USER_ID = 7;
    private static final String VOLC_MODEL = "doubao-seed-1-6";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConfigServiceImpl configService = spy(new ConfigServiceImpl());

    @Test
    void difyAndXingChenRouteToTheirSyncedCredentialWithoutBorrowing() {
        credentials("dify", credential(1, "key-a", "https://a.example.com/v1", null),
                credential(2, "key-b", "https://b.example.com/v1", null));
        DifyModelProvider dify = new DifyModelProvider();
        ReflectionTestUtils.setField(dify, "configService", configService);

        List<List<?>> difyArgs = new ArrayList<>();
        try (MockedConstruction<DifyChatModel> ignored = mockConstruction(DifyChatModel.class,
                (model, ctx) -> difyArgs.add(ctx.arguments()))) {
            dify.createChatModel(agent("dify", "key-b"), new RoleBO());
        }
        assertThat(difyArgs).containsExactly(List.of("https://b.example.com/v1", "key-b"));

        try (MockedConstruction<DifyChatModel> built = mockConstruction(DifyChatModel.class)) {
            assertThatThrownBy(() -> dify.createChatModel(agent("dify", "key-removed"), new RoleBO()))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(built.constructed()).isEmpty();
        }

        credentials("xingchen", credential(1, "key-a", "https://a.example.com", "flow-a"),
                credential(2, "key-b", "https://b.example.com", "flow-b"));
        XingChenModelProvider xc = new XingChenModelProvider();
        ReflectionTestUtils.setField(xc, "configService", configService);

        List<List<?>> xcArgs = new ArrayList<>();
        try (MockedConstruction<XingChenChatModel> ignored = mockConstruction(XingChenChatModel.class,
                (model, ctx) -> xcArgs.add(ctx.arguments().subList(0, 3)))) {
            xc.createChatModel(agent("xingchen", "key-b"), new RoleBO());
        }
        assertThat(xcArgs).containsExactly(List.of("https://b.example.com", "key-b", "flow-b"));
    }

    @Test
    void cozeFetchesTokenLazilyPerRequestAndUsesSyncedCredential() {
        ConfigBO newer = credential(9, null, null, "space-2");
        ConfigBO older = credential(4, null, null, "space-1");
        credentials("coze", newer, older);
        ProviderTokenClient tokenClient = mock(ProviderTokenClient.class);
        when(tokenClient.getToken(older)).thenReturn("token-1", "token-2");

        CozeModelProvider provider = new CozeModelProvider();
        ReflectionTestUtils.setField(provider, "configService", configService);
        ReflectionTestUtils.setField(provider, "tokenClient", tokenClient);

        List<Supplier<?>> tokenSources = new ArrayList<>();
        try (MockedConstruction<CozeChatModel> ignored = mockConstruction(CozeChatModel.class,
                (model, ctx) -> tokenSources.add((Supplier<?>) ctx.arguments().getFirst()))) {
            provider.createChatModel(agent("coze", null).setConfigName("bot-1"), new RoleBO());
        }
        verifyNoInteractions(tokenClient);
        assertThat(tokenSources).singleElement().satisfies(src -> {
            assertThat(src.get()).isEqualTo("token-1");
            assertThat(src.get()).isEqualTo("token-2");
        });
        verify(tokenClient, times(2)).getToken(older);
        assertThat(configService.getPlatformCredential(USER_ID, "coze")).isSameAs(older);

        doReturn(List.of()).when(configService)
                .listBO(9, "agent", "coze", null, null, ConfigBO.STATE_ENABLED);
        assertThatThrownBy(() -> provider.createChatModel(
                new ConfigBO().setUserId(9).setConfigName("bot-2").setProvider("coze"), new RoleBO()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void volcengineAppliesFastTierAndReasoningEffort() throws Exception {
        VolcengineModelProvider provider = new VolcengineModelProvider();

        OpenAiChatOptions.Builder fast = OpenAiChatOptions.builder().model(VOLC_MODEL);
        provider.applyProviderOptions(fast, VOLC_MODEL);
        assertThat(toJson(fast).path("service_tier").asText()).isEqualTo("fast");

        OpenAiChatOptions.Builder disabled = OpenAiChatOptions.builder().model(VOLC_MODEL);
        provider.applyThinkingOptions(disabled, false, VOLC_MODEL);
        assertThat(toJson(disabled).path("reasoning_effort").asText()).isEqualTo("minimal");

        OpenAiChatOptions.Builder enabled = OpenAiChatOptions.builder().model(VOLC_MODEL);
        provider.applyThinkingOptions(enabled, true, VOLC_MODEL);
        assertThat(toJson(enabled).has("reasoning_effort")).isFalse();
    }

    private JsonNode toJson(OpenAiChatOptions.Builder builder) throws Exception {
        return objectMapper.readTree(objectMapper.writeValueAsString(builder.build()));
    }

    private void credentials(String provider, ConfigBO... creds) {
        for (ConfigBO c : creds) {
            c.setProvider(provider);
        }
        doReturn(List.of(creds)).when(configService)
                .listBO(USER_ID, "agent", provider, null, null, ConfigBO.STATE_ENABLED);
    }

    private static ConfigBO credential(int id, String apiKey, String apiUrl, String apiSecret) {
        return new ConfigBO().setConfigId(id).setUserId(USER_ID).setConfigType("agent")
                .setApiKey(apiKey).setApiUrl(apiUrl).setApiSecret(apiSecret);
    }

    private static ConfigBO agent(String provider, String apiKey) {
        return new ConfigBO().setConfigId(100).setUserId(USER_ID).setConfigType("llm")
                .setProvider(provider).setApiKey(apiKey);
    }
}
