package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 后台权限角色选项：用户筛选与权限配置页的角色列表用。
 */
@Schema(description = "后台权限角色选项")
public record AuthRoleOptionResp(
    @Schema(description = "权限角色ID") Integer authRoleId,
    @Schema(description = "权限角色名称") String authRoleName,
    @Schema(description = "角色标识") String roleKey,
    @Schema(description = "描述") String description,
    @Schema(description = "状态") String status) {
}
