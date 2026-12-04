package com.xiaozhi.config.domain;

import com.xiaozhi.common.model.bo.ConfigBO;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/** AiConfig 聚合根不变量：补丁合并仅覆盖非空字段、身份与时间戳只读、默认变更按需发信号。 */
class AiConfigTest {

    private static final LocalDateTime CREATE_TIME = LocalDateTime.of(2026, 1, 1, 0, 0);
    private static final LocalDateTime UPDATE_TIME = LocalDateTime.of(2026, 1, 2, 0, 0);

    @Test
    void mergePatchPreservesUnprovidedFieldsAndOverridesProvidedOnes() {
        AiConfig config = savedConfig(true);

        ConfigBO snapshot = config.mergePatch(new ConfigBO());
        assertThat(snapshot.getConfigId()).isEqualTo(7);
        assertThat(snapshot.getUserId()).isEqualTo(9);
        assertThat(snapshot.getConfigName()).isEqualTo("我的模型");
        assertThat(snapshot.getApiKey()).isEqualTo("saved-key");
        assertThat(snapshot.getIsDefault()).isEqualTo(ConfigBO.DEFAULT_YES);
        assertThat(snapshot.getImageInput()).isTrue();
        assertThat(snapshot.getCreateTime()).isEqualTo(CREATE_TIME);
        assertThat(snapshot.getUpdateTime()).isEqualTo(UPDATE_TIME);

        ConfigBO merged = config.mergePatch(new ConfigBO()
                .setConfigId(999)
                .setUserId(1)
                .setApiUrl("https://form.example.com")
                .setConfigName("新名")
                .setImageInput(false));
        assertThat(merged.getConfigId()).isEqualTo(7);
        assertThat(merged.getUserId()).isEqualTo(9);
        assertThat(merged.getApiUrl()).isEqualTo("https://form.example.com");
        assertThat(merged.getConfigName()).isEqualTo("新名");
        assertThat(merged.getApiKey()).isEqualTo("saved-key");
        assertThat(merged.getImageInput()).isFalse();
        assertThat(config.getConfigName()).isEqualTo("我的模型");
        assertThat(config.pullSignals()).isEmpty();
    }

    @Test
    void updateEmitsDefaultChangedOnlyWhenTurningDefaultAndKeepsUnprovidedFields() {
        AiConfig nonDefault = savedConfig(false);
        nonDefault.update(new ConfigBO().setIsDefault(ConfigBO.DEFAULT_YES).setApiUrl("https://form.example.com"));
        assertThat(nonDefault.isDefault()).isTrue();
        assertThat(nonDefault.getApiKey()).isEqualTo("saved-key");
        assertThat(nonDefault.getApiUrl()).isEqualTo("https://form.example.com");
        assertThat(nonDefault.pullSignals())
                .containsExactly(AiConfig.DomainSignal.DEFAULT_CHANGED, AiConfig.DomainSignal.UPDATED);

        nonDefault.update(new ConfigBO().setIsDefault(ConfigBO.DEFAULT_YES));
        assertThat(nonDefault.pullSignals()).containsExactly(AiConfig.DomainSignal.UPDATED);

        nonDefault.update(new ConfigBO().setIsDefault(ConfigBO.DEFAULT_NO).setImageInput(false));
        assertThat(nonDefault.isDefault()).isFalse();
        assertThat(nonDefault.getImageInput()).isFalse();
        assertThat(nonDefault.pullSignals()).containsExactly(AiConfig.DomainSignal.UPDATED);

        assertThat(AiConfig.newConfig(9, new ConfigBO().setConfigType("llm").setImageInput(true)).getImageInput())
                .isTrue();
    }

    private static AiConfig savedConfig(boolean isDefault) {
        return AiConfig.reconstitute(7, 9, "llm", "aliyun",
                "我的模型", "备注", "chat",
                "saved-app", "saved-key", "saved-secret",
                "saved-ak", "saved-sk", "https://saved.example.com",
                false, null, true, ConfigBO.STATE_ENABLED, isDefault,
                CREATE_TIME, UPDATE_TIME);
    }
}
