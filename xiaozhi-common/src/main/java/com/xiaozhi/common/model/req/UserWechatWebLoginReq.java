package com.xiaozhi.common.model.req;

import com.xiaozhi.common.annotation.Sensitive;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

@Data
@Schema(description = "微信扫码登录请求")
public class UserWechatWebLoginReq {

    @Schema(description = "扫码回调带回的 code", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "微信登录code不能为空")
    @Sensitive
    private String code;

    @Schema(description = "扫码回调带回的 state，与发出授权地址时的一致", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "state不能为空")
    private String state;
}
