package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 提示词模板选项：选中后要把模板内容填进角色描述，所以带上内容。
 */
@Schema(description = "提示词模板选项")
public record TemplateOptionResp(
    @Schema(description = "模板ID") Integer templateId,
    @Schema(description = "模板名称") String templateName,
    @Schema(description = "模板内容") String templateContent,
    @Schema(description = "是否默认模板(1是 0否)") String isDefault) {
}
