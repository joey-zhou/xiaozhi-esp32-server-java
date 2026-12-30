package com.xiaozhi.config.domain;

import com.xiaozhi.common.model.bo.ConfigBO;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * AiConfig 聚合根 —— 表示一条 AI 模型配置（LLM / TTS / STT / VAD / Embedding 等）。
 * <p>
 * 不变式：同类默认全局只允许一条（按 configType + modelType 维度，不含 userId），由 ConfigRepository.save 维护。
 * <p>
 * 删除是软删：{@link #disable()} 把 state 置为停用并取消默认，再经 ConfigRepository.save 落库。
 * 配置没有单独的「停用」操作，停用态就是已删，读路径默认只查启用的。
 */
@Getter
public class AiConfig {

    public enum DomainSignal { DEFAULT_CHANGED, UPDATED, DISABLED }

    // ── 标识 ─────────────────────────────────────────────────────────────────
    private Integer       configId;
    private Integer       userId;

    // ── 元数据 ────────────────────────────────────────────────────────────────
    private String configName;
    private String configDesc;
    private String configType;
    private String modelType;
    private String provider;

    // ── 凭证 ──────────────────────────────────────────────────────────────────
    private String appId;
    private String apiKey;
    private String apiSecret;
    private String ak;
    private String sk;
    private String apiUrl;

    // ── 能力 ──────────────────────────────────────────────────────────────────
    private Boolean enableThinking;
    private Integer contextLength;
    private Boolean imageInput;

    // ── 状态 ──────────────────────────────────────────────────────────────────
    private String  state;
    private boolean isDefault;

    // ── 时间戳 ────────────────────────────────────────────────────────────────
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    private final List<DomainSignal> signals = new ArrayList<>();

    /** 仅供 ConfigConverter 重建使用 */
    public AiConfig() {}

    // ── 工厂方法 ──────────────────────────────────────────────────────────────

    public static AiConfig newConfig(Integer userId, String configType, String provider,
                                     String configName, String configDesc, String modelType,
                                     String appId, String apiKey, String apiSecret,
                                     String ak, String sk, String apiUrl,
                                     Boolean enableThinking, Integer contextLength, Boolean imageInput,
                                     boolean isDefault) {
        AiConfig c = new AiConfig();
        c.userId     = userId;
        c.configType = configType;
        c.provider   = provider;
        c.configName = configName;
        c.configDesc = configDesc;
        c.modelType  = modelType;
        c.appId      = appId;
        c.apiKey     = apiKey;
        c.apiSecret  = apiSecret;
        c.ak         = ak;
        c.sk         = sk;
        c.apiUrl     = apiUrl;
        c.enableThinking = enableThinking;
        c.contextLength = contextLength;
        c.imageInput = imageInput;
        c.state      = ConfigBO.STATE_ENABLED;
        c.isDefault  = isDefault;
        if (isDefault) c.signals.add(DomainSignal.DEFAULT_CHANGED);
        return c;
    }

    public static AiConfig newConfig(Integer userId, ConfigBO bo) {
        return newConfig(userId, bo.getConfigType(), bo.getProvider(),
                bo.getConfigName(), bo.getConfigDesc(), bo.getModelType(),
                bo.getAppId(), bo.getApiKey(), bo.getApiSecret(),
                bo.getAk(), bo.getSk(), bo.getApiUrl(),
                bo.getEnableThinking(), bo.getContextLength(), bo.getImageInput(), ConfigBO.DEFAULT_YES.equals(bo.getIsDefault()));
    }

    /** 从持久层重建聚合根（Repository 专用，不产生任何信号）。 */
    public static AiConfig reconstitute(Integer configId, Integer userId,
                                        String configType, String provider,
                                        String configName, String configDesc, String modelType,
                                        String appId, String apiKey, String apiSecret,
                                        String ak, String sk, String apiUrl,
                                        Boolean enableThinking, Integer contextLength, Boolean imageInput,
                                        String state, boolean isDefault,
                                        LocalDateTime createTime, LocalDateTime updateTime) {
        AiConfig c = new AiConfig();
        c.configId   = configId;
        c.userId     = userId;
        c.configType = configType;
        c.provider   = provider;
        c.configName = configName;
        c.configDesc = configDesc;
        c.modelType  = modelType;
        c.appId      = appId;
        c.apiKey     = apiKey;
        c.apiSecret  = apiSecret;
        c.ak         = ak;
        c.sk         = sk;
        c.apiUrl     = apiUrl;
        c.enableThinking = enableThinking;
        c.contextLength = contextLength;
        c.imageInput = imageInput;
        c.state      = state;
        c.isDefault  = isDefault;
        c.createTime = createTime;
        c.updateTime = updateTime;
        return c;
    }

    // ── 行为方法 ──────────────────────────────────────────────────────────────

    public void update(ConfigBO bo) {
        update(bo.getConfigName(), bo.getConfigDesc(), bo.getModelType(), bo.getProvider(),
                bo.getAppId(), bo.getApiKey(), bo.getApiSecret(), bo.getAk(), bo.getSk(),
                bo.getApiUrl(), bo.getEnableThinking(), bo.getContextLength(), bo.getImageInput(),
                bo.getIsDefault() == null ? null : ConfigBO.DEFAULT_YES.equals(bo.getIsDefault()));
    }

    public void update(String configName, String configDesc, String modelType, String provider,
                       String appId, String apiKey, String apiSecret, String ak, String sk,
                       String apiUrl, Boolean enableThinking, Integer contextLength, Boolean imageInput,
                       Boolean isDefault) {
        String oldModelType = this.modelType;
        boolean oldIsDefault = this.isDefault;
        this.configName = merge(configName, this.configName);
        this.configDesc = merge(configDesc, this.configDesc);
        this.modelType  = merge(modelType,  this.modelType);
        this.provider   = merge(provider,   this.provider);
        this.appId      = merge(appId,      this.appId);
        this.apiKey     = merge(apiKey,     this.apiKey);
        this.apiSecret  = merge(apiSecret,  this.apiSecret);
        this.ak         = merge(ak,         this.ak);
        this.sk         = merge(sk,         this.sk);
        this.apiUrl     = merge(apiUrl,     this.apiUrl);
        this.enableThinking = merge(enableThinking, this.enableThinking);
        this.contextLength = merge(contextLength, this.contextLength);
        this.imageInput = merge(imageInput, this.imageInput);
        boolean mergedDefault = merge(isDefault, oldIsDefault);
        // 保持默认不变但改了 modelType 时，llm 的默认约束键会跟着变（configType:modelType），
        // 必须一并触发 resetDefault，否则会撞上新 modelType 下已有的默认，报唯一索引冲突
        boolean modelTypeChanged = !Objects.equals(this.modelType, oldModelType);
        if (mergedDefault && (!oldIsDefault || modelTypeChanged)) {
            signals.add(DomainSignal.DEFAULT_CHANGED);
        }
        this.isDefault = mergedDefault;
        signals.add(DomainSignal.UPDATED);
    }

    /**
     * 按 patch 覆盖自身字段并返回合并结果，patch 未提供的字段取自身当前值。
     * <p>纯查询：不改变自身状态，不产生信号。
     * <p>判定「未提供」只认 null，空白串必须在 Req → BO 边界就规范成 null。
     * <p>身份（configId、userId）与时间戳恒取自身，patch 改不动。
     */
    public ConfigBO mergePatch(ConfigBO patch) {
        return new ConfigBO()
                .setConfigId(this.configId)
                .setUserId(this.userId)
                .setConfigName(merge(patch.getConfigName(), this.configName))
                .setConfigDesc(merge(patch.getConfigDesc(), this.configDesc))
                .setConfigType(merge(patch.getConfigType(), this.configType))
                .setModelType(merge(patch.getModelType(), this.modelType))
                .setProvider(merge(patch.getProvider(), this.provider))
                .setAppId(merge(patch.getAppId(), this.appId))
                .setApiKey(merge(patch.getApiKey(), this.apiKey))
                .setApiSecret(merge(patch.getApiSecret(), this.apiSecret))
                .setAk(merge(patch.getAk(), this.ak))
                .setSk(merge(patch.getSk(), this.sk))
                .setApiUrl(merge(patch.getApiUrl(), this.apiUrl))
                .setState(merge(patch.getState(), this.state))
                .setIsDefault(merge(patch.getIsDefault(), this.isDefault ? ConfigBO.DEFAULT_YES : ConfigBO.DEFAULT_NO))
                .setEnableThinking(merge(patch.getEnableThinking(), this.enableThinking))
                .setContextLength(merge(patch.getContextLength(), this.contextLength))
                .setImageInput(merge(patch.getImageInput(), this.imageInput))
                .setCreateTime(this.createTime)
                .setUpdateTime(this.updateTime);
    }

    /** 合并单个字段：patch 提供了值就用 patch 的，否则保留当前值。 */
    private static <T> T merge(T patchValue, T currentValue) {
        return patchValue == null ? currentValue : patchValue;
    }

    /** 软删除：禁用并取消默认。 */
    public void disable() {
        this.state     = ConfigBO.STATE_DISABLED;
        this.isDefault = false;
        signals.add(DomainSignal.DISABLED);
    }

    /** 已被删除（软删）的配置不能再改、再删 */
    public boolean isDisabled() {
        return ConfigBO.STATE_DISABLED.equals(state);
    }

    /** insert 后由 Repository 回填自增主键，不产生信号。 */
    public void assignId(Integer configId) {
        this.configId = configId;
    }

    /**
     * 回填本次实际落库的时间戳（Repository 专用，不产生信号）。
     * <p>两个时间戳由 MyBatis-Plus 自动填充生成，聚合根自己算不出来。写路径靠这次回填拿到与库里
     * 一致的值，出参就不必再查一遍配置表。传 null 表示本次写入没有产生该时间戳，保留原值。
     */
    public void markPersisted(LocalDateTime createTime, LocalDateTime updateTime) {
        if (createTime != null) this.createTime = createTime;
        if (updateTime != null) this.updateTime = updateTime;
    }

    /** 取出并清空信号队列，供 Repository 发布领域事件。 */
    public List<DomainSignal> pullSignals() {
        List<DomainSignal> s = List.copyOf(signals);
        signals.clear();
        return s;
    }
}
