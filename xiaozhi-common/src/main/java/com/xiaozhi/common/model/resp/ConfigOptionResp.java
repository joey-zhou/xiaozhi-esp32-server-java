package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 配置选项：选模型、选合成与识别服务用，不带任何凭据字段。
 */
@Schema(description = "配置选项")
public record ConfigOptionResp(
    @Schema(description = "配置ID") Integer configId,
    @Schema(description = "配置名称") String configName,
    @Schema(description = "配置描述") String configDesc,
    @Schema(description = "服务提供商") String provider,
    @Schema(description = "模型类型") String modelType) {
}
