package com.xiaozhi.config.infrastructure.convert;

import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.config.dal.mysql.dataobject.ConfigDO;
import com.xiaozhi.config.domain.AiConfig;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * ConfigDO ↔ AiConfig 聚合根转换器。
 */
@Component
public class ConfigConverter {

    /** DO → 聚合根（重建） */
    public AiConfig toDomain(ConfigDO d) {
        if (d == null) return null;
        return AiConfig.reconstitute(
                d.getConfigId(), d.getUserId(),
                d.getConfigType(), d.getProvider(),
                d.getConfigName(), d.getConfigDesc(), d.getModelType(),
                d.getAppId(), d.getApiKey(), d.getApiSecret(),
                d.getAk(), d.getSk(), d.getApiUrl(),
                d.getEnableThinking(), d.getContextLength(), d.getImageInput(),
                d.getState(), ConfigBO.DEFAULT_YES.equals(d.getIsDefault()),
                d.getCreateTime(), d.getUpdateTime());
    }

    /** 聚合根 → DO（持久化） */
    public ConfigDO toDO(AiConfig c) {
        ConfigDO d = new ConfigDO();
        d.setConfigId(c.getConfigId());
        d.setUserId(c.getUserId());
        d.setConfigName(c.getConfigName());
        d.setConfigDesc(c.getConfigDesc());
        d.setConfigType(c.getConfigType());
        d.setModelType(c.getModelType());
        d.setProvider(c.getProvider());
        d.setAppId(c.getAppId());
        d.setApiKey(c.getApiKey());
        d.setApiSecret(c.getApiSecret());
        d.setAk(c.getAk());
        d.setSk(c.getSk());
        d.setApiUrl(c.getApiUrl());
        d.setState(StringUtils.hasText(c.getState()) ? c.getState() : ConfigBO.STATE_ENABLED);
        d.setIsDefault(c.isDefault() ? ConfigBO.DEFAULT_YES : ConfigBO.DEFAULT_NO);
        d.setEnableThinking(c.getEnableThinking());
        d.setContextLength(c.getContextLength());
        d.setImageInput(c.getImageInput());
        return d;
    }
}
