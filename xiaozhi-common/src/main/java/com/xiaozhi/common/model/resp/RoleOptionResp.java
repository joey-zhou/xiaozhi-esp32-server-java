package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 角色选项：下拉与名称回显用，只给这几个字段。完整信息走分页接口。
 */
@Schema(description = "角色选项")
public record RoleOptionResp(
    @Schema(description = "角色ID") Integer roleId,
    @Schema(description = "角色名称") String roleName,
    @Schema(description = "角色描述") String roleDesc,
    @Schema(description = "头像") String avatar,
    @Schema(description = "是否默认角色(1是 0否)") String isDefault) {
}
