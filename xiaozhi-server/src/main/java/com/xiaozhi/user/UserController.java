package com.xiaozhi.user;

import com.xiaozhi.server.web.BaseController;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaIgnore;
import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.annotation.CheckOwner;
import com.xiaozhi.common.model.req.UserCheckReq;
import com.xiaozhi.common.model.req.UserLoginReq;
import com.xiaozhi.common.model.req.UserPageReq;
import com.xiaozhi.common.model.req.UserRegisterReq;
import com.xiaozhi.common.model.req.UserResetPasswordReq;
import com.xiaozhi.common.model.req.UserSendCaptchaReq;
import com.xiaozhi.common.model.req.UserTelLoginReq;
import com.xiaozhi.common.model.req.UserUpdateReq;
import com.xiaozhi.common.model.req.UserWechatLoginReq;
import com.xiaozhi.common.model.req.UserWechatWebLoginReq;
import com.xiaozhi.common.model.req.WechatAuthorizeReq;
import com.xiaozhi.common.model.resp.LoginResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.resp.UserResp;
import com.xiaozhi.common.model.resp.WechatAuthorizeResp;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.server.web.TrustedProxyPolicy;
import com.xiaozhi.user.service.UserService;
import com.xiaozhi.user.service.WxLoginService;
import com.xiaozhi.verifycode.VerifyCodeAppService;
import com.xiaozhi.common.web.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/user")
@Tag(name = "用户管理", description = "用户相关操作")
public class UserController extends BaseController {

    @Resource
    private UserAppService userAppService;

    @Resource
    private WxLoginService wxLoginService;

    @Resource
    private UserService userService;

    @Resource
    private VerifyCodeAppService verifyCodeAppService;

    @Resource
    private TrustedProxyPolicy trustedProxyPolicy;

    @GetMapping("/check-token")
    @Operation(summary = "检查Token有效性", description = "验证当前Token是否有效，有效则返回用户信息")
    public ApiResponse<LoginResp> checkToken() {
        return ApiResponse.success(userAppService.currentLogin(CurrentUser.id()));
    }

    @PostMapping("/logout")
    @AuditLog(module = "用户管理", operation = "退出登录")
    @Operation(summary = "退出登录", description = "注销当前会话的 Token，注销后该 Token 立即失效")
    public ApiResponse<Void> logout() {
        StpUtil.logout();
        return ApiResponse.success("退出成功");
    }

    @SaIgnore
    @PostMapping("/login")
    @AuditLog(module = "用户管理", operation = "用户登录")
    @Operation(summary = "用户名密码登录", description = "使用用户名/邮箱/手机号和密码进行登录")
    public ApiResponse<LoginResp> login(@Valid @RequestBody UserLoginReq req, HttpServletRequest request) {
        return ApiResponse.success(userAppService.signIn(req.getUsername(), req.getPassword(),
                trustedProxyPolicy.resolveClientIp(request)));
    }

    @SaIgnore
    @PostMapping("/tel-login")
    @AuditLog(module = "用户管理", operation = "手机号登录")
    @Operation(summary = "手机号验证码登录", description = "使用手机号和验证码登录，未注册自动注册")
    public ApiResponse<LoginResp> telLogin(@Valid @RequestBody UserTelLoginReq req, HttpServletRequest request) {
        return ApiResponse.success(userAppService.signInByTel(req.getTel(), req.getCode(),
                trustedProxyPolicy.resolveClientIp(request)));
    }

    @SaIgnore
    @PostMapping("/wx-login")
    @ResponseBody
    @AuditLog(module = "用户管理", operation = "微信登录")
    @Operation(summary = "微信登录", description = "使用微信 code 登录，未注册自动注册")
    public ApiResponse<LoginResp> wxLogin(@Valid @RequestBody UserWechatLoginReq req, HttpServletRequest request) {
        return ApiResponse.success(userAppService.signInByWechat(req.getCode(), trustedProxyPolicy.resolveClientIp(request)));
    }

    @SaIgnore
    @GetMapping("/wx-web-login/authorize")
    @Operation(summary = "微信扫码登录授权地址", description = "前端跳到返回的地址展示二维码，扫完带着 code 与 state 回到 redirectUri")
    public ApiResponse<WechatAuthorizeResp> wxWebAuthorize(@Valid WechatAuthorizeReq req) {
        return ApiResponse.success(new WechatAuthorizeResp(wxLoginService.webAuthorizeUrl(req.getRedirectUri())));
    }

    @SaIgnore
    @PostMapping("/wx-web-login")
    @AuditLog(module = "用户管理", operation = "微信扫码登录")
    @Operation(summary = "微信扫码登录", description = "用扫码回调带回的 code 与 state 登录，未注册自动注册；与小程序同一 unionId 的认成同一个用户")
    public ApiResponse<LoginResp> wxWebLogin(@Valid @RequestBody UserWechatWebLoginReq req, HttpServletRequest request) {
        return ApiResponse.success(userAppService.signInByWechatWeb(req.getCode(), req.getState(),
                trustedProxyPolicy.resolveClientIp(request)));
    }

    @SaIgnore
    @PostMapping("")
    @AuditLog(module = "用户管理", operation = "用户注册")
    @Operation(summary = "用户注册", description = "新用户注册")
    public ApiResponse<UserResp> create(@Valid @RequestBody UserRegisterReq req) {
        return ApiResponse.success(userAppService.register(req));
    }

    @GetMapping("")
    @ResponseBody
    @SaCheckPermission("system:user:api:list")
    @Operation(summary = "根据条件查询用户信息列表", description = "返回用户信息列表")
    public ApiResponse<PageResult<UserResp>> queryUsers(@Valid UserPageReq req) {
        return ApiResponse.success(userAppService.page(req));
    }

    @PutMapping("/{userId}")
    @SaCheckPermission("system:setting:account:api:update")
    @CheckOwner(resource = "user", id = "#userId")
    @AuditLog(module = "用户管理", operation = "更新用户信息")
    @Operation(summary = "修改用户信息", description = "更新用户个人信息")
    public ApiResponse<UserResp> update(@PathVariable Integer userId, @Valid @RequestBody UserUpdateReq req) {
        return ApiResponse.success(userAppService.update(userId, req));
    }

    @PutMapping("/{userId}/state")
    @SaCheckPermission("system:user:api:update")
    @CheckOwner(resource = "user", id = "#userId")
    @AuditLog(module = "用户管理", operation = "启用禁用账号")
    @Operation(summary = "启用/禁用账号", description = "state 取 1-正常、0-禁用；禁用后该账号已签发的 Token 立即失效")
    public ApiResponse<UserResp> updateState(@PathVariable Integer userId, @RequestParam String state) {
        return ApiResponse.success(userAppService.changeState(CurrentUser.id(), userId, state));
    }

    @SaIgnore
    @PostMapping("/resetPassword")
    @AuditLog(module = "用户管理", operation = "重置密码")
    @Operation(summary = "重置密码", description = "通过邮箱验证码重置密码")
    public ApiResponse<Void> resetPassword(@Valid @RequestBody UserResetPasswordReq req) {
        userAppService.resetPassword(req);
        return ApiResponse.success("密码重置成功");
    }

    @SaIgnore
    @PostMapping("/sendEmailCaptcha")
    @Operation(summary = "发送邮箱验证码", description = "向指定邮箱发送验证码")
    @AuditLog(module = "用户管理", operation = "发送邮箱验证码")
    public ApiResponse<Void> sendEmailCaptcha(@Valid @RequestBody UserSendCaptchaReq req) {
        verifyCodeAppService.sendEmailCaptcha(req);
        return ApiResponse.success();
    }

    @SaIgnore
    @PostMapping("/sendSmsCaptcha")
    @Operation(summary = "发送短信验证码", description = "向指定手机号发送验证码")
    @AuditLog(module = "用户管理", operation = "发送短信验证码")
    public ApiResponse<Void> sendSmsCaptcha(@Valid @RequestBody UserSendCaptchaReq req) {
        verifyCodeAppService.sendSmsCaptcha(req);
        return ApiResponse.success();
    }

    @SaIgnore
    @GetMapping("/checkUser")
    @ResponseBody
    @Operation(summary = "检查用户名和手机号是否已存在", description = "返回检查结果")
    public ApiResponse<Void> checkUser(@Valid UserCheckReq req) {
        userService.requireUnregistered(req.getTel(), req.getEmail(), req.getUsername());
        return ApiResponse.success();
    }
}
