package com.xiaozhi.config;

import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.req.BasePageReq;
import com.xiaozhi.common.model.req.ConfigCreateReq;
import com.xiaozhi.common.model.req.ConfigOptionReq;
import com.xiaozhi.common.model.req.ConfigPageReq;
import com.xiaozhi.common.model.req.ConfigUpdateReq;
import com.xiaozhi.common.model.resp.ConfigOptionResp;
import com.xiaozhi.common.model.resp.ConfigResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.config.convert.ConfigConvert;
import com.xiaozhi.config.domain.AiConfig;
import com.xiaozhi.config.domain.repository.ConfigRepository;
import com.xiaozhi.config.service.ConfigService;
import jakarta.annotation.Resource;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 配置的读写编排：Req/Resp ↔ BO 转换、聚合根存取的事务边界，写前拦截规则见 {@link ConfigChangePolicy}。
 * <p>拿配置去 Provider 试拨不在这里，见 {@link ConfigTestAppService}。
 */
@Service
public class ConfigAppService {

    @Resource
    private ConfigService configService;

    @Resource
    private ConfigConvert configConvert;

    @Resource
    private ConfigRepository configRepository;

    @Resource
    private ConfigChangePolicy configChangePolicy;

    public PageResult<ConfigResp> page(ConfigPageReq req, Integer userId) {
        ConfigPageReq r = req == null ? new ConfigPageReq() : req;
        return configService.page(r.getPageNo(), r.getPageSize(),
            r.getConfigType(), r.getConfigName(), r.getModelType(),
            r.getProvider(), r.getIsDefault(), r.getState(), userId)
            .map(configConvert::toResp);
    }

    /** 选项与分页同一个查询、同样按用户过滤，一次最多取一页的上限 */
    public List<ConfigOptionResp> options(ConfigOptionReq req, Integer userId) {
        return configService.page(1, BasePageReq.MAX_PAGE_SIZE,
            req.getConfigType(), null, req.getModelType(), null, null, null, userId)
            .getList().stream().map(configConvert::toOptionResp).toList();
    }

    @Transactional
    public ConfigResp create(ConfigCreateReq req, Integer userId, boolean storageSwitchConfirmed) {
        configChangePolicy.checkCreate(req, storageSwitchConfirmed);
        AiConfig config = AiConfig.newConfig(userId, configConvert.toBO(req));
        configRepository.save(config);
        return configConvert.toResp(config);
    }

    @Transactional
    public ConfigResp update(Integer configId, ConfigUpdateReq req, boolean storageSwitchConfirmed) {
        AiConfig config = requireLive(configId);
        // 拦截规则要的是改动前的值：空补丁合并出的就是聚合根当前字段的快照，不用再单独查一次配置
        ConfigBO before = config.mergePatch(new ConfigBO());
        configChangePolicy.checkUpdate(before, req, storageSwitchConfirmed);
        config.update(configConvert.toBO(req));
        configRepository.save(config);
        configService.followAgentCredential(before, config.mergePatch(new ConfigBO()));
        return configConvert.toResp(config);
    }

    /** 删除是软删：取聚合根停用并取消默认，再照常保存 */
    @Transactional
    public void delete(Integer configId, boolean storageSwitchConfirmed) {
        AiConfig config = requireLive(configId);
        configChangePolicy.checkDelete(config.mergePatch(new ConfigBO()), storageSwitchConfirmed);
        config.disable();
        configRepository.save(config);
    }

    /** 已删除的配置对改、删都按不存在处理 */
    private AiConfig requireLive(Integer configId) {
        return configRepository.findById(configId)
                .filter(config -> !config.isDisabled())
                .orElseThrow(() -> new ResourceNotFoundException("配置不存在或无权访问"));
    }
}
