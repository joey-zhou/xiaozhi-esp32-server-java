package com.xiaozhi.user.service;

import java.util.Map;

/**
 * 微信登录：小程序用 jscode2session，网页用开放平台的扫码登录
 */
public interface WxLoginService {

    /**
     * 获取微信登录信息
     *
     * @param code 微信登录code
     * @return 包含openid和session_key的Map
     */
    Map<String, String> getWxLoginInfo(String code);

    /**
     * 网页扫码登录的授权地址。state 记下来，回调时核对一次就作废
     *
     * @param redirectUri 扫码后回到的前端页面，域名要在开放平台登记过
     * @throws IllegalStateException 没配网站应用的 AppID/AppSecret
     */
    String webAuthorizeUrl(String redirectUri);

    /**
     * 用扫码回调带回的 code 换身份
     *
     * @throws IllegalArgumentException state 不对或已过期，或微信拒绝了这个 code
     */
    WechatIdentity exchangeWebCode(String code, String state);

    /** 同一开放平台下的小程序与网站应用 unionId 相同，openId 各是各的 */
    record WechatIdentity(String openId, String unionId) {
    }
}
