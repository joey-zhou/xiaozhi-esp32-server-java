package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
@Schema(description = "配置选项查询")
public class ConfigOptionReq {

    @NotBlank(message = "配置类型不能为空")
    @Schema(description = "配置类型", requiredMode = Schema.RequiredMode.REQUIRED)
    private String configType;

    @Schema(description = "模型类型，只对 llm 有意义")
    private String modelType;
}
