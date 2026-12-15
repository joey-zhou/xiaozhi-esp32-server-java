package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 智能体选项：角色选模型时列出各平台的智能体。
 */
@Schema(description = "智能体选项")
public record AgentOptionResp(
    @Schema(description = "配置ID") Integer configId,
    @Schema(description = "平台") String provider,
    @Schema(description = "智能体名称") String agentName,
    @Schema(description = "智能体描述") String agentDesc) {
}
