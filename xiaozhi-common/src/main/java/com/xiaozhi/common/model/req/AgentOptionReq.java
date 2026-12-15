package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
@Schema(description = "智能体选项查询")
public class AgentOptionReq {

    @NotBlank(message = "平台不能为空")
    @Schema(description = "平台", requiredMode = Schema.RequiredMode.REQUIRED)
    private String provider;
}
