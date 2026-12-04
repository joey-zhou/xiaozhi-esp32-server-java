package com.xiaozhi.ai.llm.factory;

import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.event.AiConfigChangedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ChatModelFactory 路由、停用回退、多维缓存键与配置变更失效不变量 */
@ExtendWith(MockitoExtension.class)
class ChatModelFactoryTest {

    @Mock
    private ConfigService configService;
    @Mock
    private ChatModelProvider stubProvider;
    @Mock
    private ChatModelProvider openAiProvider;
    @Mock
    private ChatModel stubModel;
    @Mock
    private ChatModel fallbackModel;
    @Mock
    private EmbeddingModel embeddingModel;
    @Mock
    private EmbeddingModel rebuiltEmbeddingModel;

    private ChatModelFactory factory;

    @BeforeEach
    void setUp() {
        when(stubProvider.getProviderName()).thenReturn("stub");
        when(openAiProvider.getProviderName()).thenReturn("openai");
        factory = new ChatModelFactory(List.of(stubProvider, openAiProvider));
        ReflectionTestUtils.setField(factory, "configService", configService);
    }

    @Test
    void routingAndDisabledFallbackWorkAsExpected() {
        RoleBO role = new RoleBO();
        role.setModelId(11);
        ConfigBO cfg = new ConfigBO().setConfigId(11).setProvider("stub");
        when(configService.getConfig(11)).thenReturn(cfg);
        when(stubProvider.createChatModel(any(), any())).thenReturn(stubModel);

        assertThat(factory.getChatModel(role)).isSameAs(stubModel);
        assertThat(factory.getChatModel(role)).isSameAs(stubModel);
        verify(stubProvider, times(1)).createChatModel(cfg, role);

        RoleBO unknown = new RoleBO();
        unknown.setModelId(22);
        ConfigBO unknownCfg = new ConfigBO().setConfigId(22).setProvider("unknown");
        when(configService.getConfig(22)).thenReturn(unknownCfg);
        when(openAiProvider.createChatModel(any(), any())).thenReturn(fallbackModel);
        assertThat(factory.getChatModel(unknown)).isSameAs(fallbackModel);

        RoleBO disabledRole = new RoleBO();
        disabledRole.setRoleName("小助手");
        disabledRole.setModelId(33);
        when(configService.getConfig(33)).thenReturn(new ConfigBO().setConfigId(33).setProvider("stub").setState(ConfigBO.STATE_DISABLED));
        ConfigBO defaultCfg = new ConfigBO().setConfigId(99).setProvider("stub");
        when(configService.getDefaultConfig("llm", ConfigBO.ModelType.chat.getValue())).thenReturn(defaultCfg);
        when(stubProvider.createChatModel(defaultCfg, disabledRole)).thenReturn(stubModel, fallbackModel);
        assertThat(factory.getChatModel(disabledRole)).isSameAs(stubModel);
        factory.removeCache(99);
        assertThat(factory.getChatModel(disabledRole)).isSameAs(fallbackModel);

        when(configService.getDefaultConfig("llm", ConfigBO.ModelType.chat.getValue())).thenReturn(null);
        factory.removeCache(99);
        assertThatThrownBy(() -> factory.getChatModel(disabledRole))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("小助手").hasMessageContaining("已停用");

        ConfigBO visionCfg = new ConfigBO().setConfigId(34).setProvider("stub");
        when(configService.getDefaultConfig("llm", ConfigBO.ModelType.vision.getValue())).thenReturn(visionCfg);
        assertThat(factory.getVisionModel()).isSameAs(stubModel);
    }

    @Test
    void cacheKeysAndScopedEvictionIsolateModelsAndCredentials() {
        RoleBO r1 = role(1, 0.7, 0.9);
        assertThat(ChatModelFactory.cacheKey(1, r1))
                .isEqualTo(ChatModelFactory.cacheKey(1, role(1, 0.7, 0.9)))
                .isNotEqualTo(ChatModelFactory.cacheKey(1, role(1, 0.9, 0.9)))
                .isNotEqualTo(ChatModelFactory.cacheKey(1, role(1, 0.7, 0.5)))
                .isNotEqualTo(ChatModelFactory.cacheKey(2, r1));
        assertThat(ChatModelFactory.cacheKey(11, r1)).startsWith("11:").doesNotStartWith("1:");

        RoleBO role1 = new RoleBO();
        role1.setModelId(1);
        RoleBO role11 = new RoleBO();
        role11.setModelId(11);
        ConfigBO cfg1 = new ConfigBO().setConfigId(1).setProvider("stub");
        ConfigBO cfg11 = new ConfigBO().setConfigId(11).setProvider("stub");
        when(configService.getConfig(1)).thenReturn(cfg1);
        when(configService.getConfig(11)).thenReturn(cfg11);
        when(stubProvider.createChatModel(cfg1, role1)).thenReturn(stubModel, fallbackModel);
        when(stubProvider.createChatModel(cfg11, role11)).thenReturn(stubModel);

        factory.getChatModel(role1);
        ChatModel cached11 = factory.getChatModel(role11);
        factory.removeCache(1);
        assertThat(factory.getChatModel(role1)).isSameAs(fallbackModel);
        assertThat(factory.getChatModel(role11)).isSameAs(cached11);

        ConfigBO embCfg = new ConfigBO().setConfigId(44).setProvider("stub");
        when(configService.getConfig(44)).thenReturn(embCfg);
        when(stubProvider.createEmbeddingModel(embCfg)).thenReturn(embeddingModel, rebuiltEmbeddingModel);
        assertThat(factory.getEmbeddingModel(44)).isSameAs(embeddingModel);
        assertThat(factory.getEmbeddingModel(44)).isSameAs(embeddingModel);
        factory.removeCache(44);
        assertThat(factory.getEmbeddingModel(44)).isSameAs(rebuiltEmbeddingModel);

        RoleBO agentRole = new RoleBO();
        agentRole.setModelId(60);
        ConfigBO agent = new ConfigBO().setConfigId(60).setProvider("stub");
        ConfigBO credential = new ConfigBO().setConfigId(5).setConfigType("agent").setProvider("stub");
        when(configService.getConfig(60)).thenReturn(agent);
        when(configService.getBO(5)).thenReturn(credential);
        when(configService.listAgentModels(credential)).thenReturn(List.of(agent));
        when(stubProvider.createChatModel(agent, agentRole)).thenReturn(stubModel, fallbackModel);

        factory.getChatModel(agentRole);
        factory.onAiConfigChanged(new AiConfigChangedEvent(this, "agent", 5));
        assertThat(factory.getChatModel(agentRole)).isSameAs(fallbackModel);
        verify(openAiProvider, never()).createEmbeddingModel(any());
    }

    private static RoleBO role(int modelId, Double temperature, Double topP) {
        RoleBO role = new RoleBO();
        role.setModelId(modelId);
        role.setTemperature(temperature);
        role.setTopP(topP);
        return role;
    }
}
