package com.xiaozhi.common.model.req;

import com.xiaozhi.common.annotation.Tel;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import lombok.Data;

@Data
@Schema(description = "用户占用检查请求")
public class UserCheckReq {

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "邮箱")
    @Email(message = "邮箱格式不正确")
    private String email;

    @Schema(description = "手机号")
    @Tel
    private String tel;
}
