package com.xiaozhi.config.domain.repository;

import com.xiaozhi.config.domain.AiConfig;

import java.util.Optional;

/**
 * AiConfig 聚合根仓储接口（领域层定义，基础设施层实现）。
 * <p>
 * save() 时自动维护「同 configType（llm 再按 modelType）下全局唯一默认」不变式，不按 userId 区分。
 */
public interface ConfigRepository {

    /** 按 configId 加载聚合根 */
    Optional<AiConfig> findById(Integer configId);

    /**
     * 持久化聚合根（新建或更新）。
     * <p>若聚合根携带 DEFAULT_CHANGED 信号，实现需先 resetDefault 再保存，然后清空缓存。
     */
    void save(AiConfig config);
}
