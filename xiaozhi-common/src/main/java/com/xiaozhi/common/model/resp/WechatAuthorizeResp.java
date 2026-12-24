package com.xiaozhi.common.model.resp;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "微信扫码登录授权地址")
public record WechatAuthorizeResp(@Schema(description = "跳过去展示二维码的地址") String url) {
}
