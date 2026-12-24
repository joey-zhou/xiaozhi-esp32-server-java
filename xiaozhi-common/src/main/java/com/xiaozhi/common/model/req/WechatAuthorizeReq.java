package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

@Data
@Schema(description = "微信扫码登录授权地址请求")
public class WechatAuthorizeReq {

    @Schema(description = "扫码后回到的前端页面地址，域名要在微信开放平台登记过", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotBlank(message = "回调地址不能为空")
    @Pattern(regexp = "^https?://.+", message = "回调地址不合法")
    private String redirectUri;
}
