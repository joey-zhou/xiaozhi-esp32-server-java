package com.xiaozhi.user;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.xiaozhi.authrole.convert.AuthRoleConvert;
import com.xiaozhi.authrole.service.AuthRoleService;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.exception.UserPasswordNotMatchException;
import com.xiaozhi.common.model.bo.UserAuthBO;
import com.xiaozhi.common.model.bo.UserBO;
import com.xiaozhi.common.model.req.UserPageReq;
import com.xiaozhi.common.model.req.UserRegisterReq;
import com.xiaozhi.common.model.req.UserResetPasswordReq;
import com.xiaozhi.common.model.req.UserUpdateReq;
import com.xiaozhi.common.model.resp.AuthRoleResp;
import com.xiaozhi.common.model.resp.LoginResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.resp.PermissionTreeResp;
import com.xiaozhi.common.model.resp.UserResp;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.permission.convert.PermissionConvert;
import com.xiaozhi.permission.service.PermissionService;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.security.service.AuthenticationService;
import com.xiaozhi.template.service.TemplateService;
import com.xiaozhi.user.convert.UserConvert;
import com.xiaozhi.user.service.UserService;
import com.xiaozhi.userauth.service.UserAuthService;
import com.xiaozhi.user.service.WxLoginService;
import com.xiaozhi.user.service.WxLoginService.WechatIdentity;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.JsonUtil;
import com.xiaozhi.verifycode.service.VerifyCodeService;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 用户领域应用服务。
 * <p>
 * 职责：编排 Controller → Domain Service 之间的流程，包括：
 * <ul>
 *   <li>Req/Resp ↔ BO 转换</li>
 *   <li>跨领域编排（注册时：复制角色模板、创建虚拟设备）</li>
 *   <li>认证协调（登录、密码加密、验证码校验）</li>
 *   <li>登录响应组装（Token、权限、角色信息）</li>
 * </ul>
 */
@Service
public class UserAppService {

    /** 新用户的默认角色与模板从这个用户名下复制，即 V1 初始化的那个管理员；只是种子来源，判定管理员走 UserService.isAdmin */
    private static final Integer SEED_OWNER_USER_ID = 1;

    private static final String LOGIN_FAILED = "账号或密码错误";

    /** 账号不存在时拿它跑一次密码校验，让两种失败的耗时对齐；首次用时生成 */
    private volatile String dummyPasswordHash;
    /** 小程序登录；网页扫码是开放平台的网站应用，openId 与小程序不同，两者靠 unionId 认成同一个人 */
    private static final String PLATFORM_WECHAT = "wechat";
    private static final String PLATFORM_WECHAT_WEB = "wechat_web";
    private static final int TOKEN_EXPIRE_SECONDS = 2592000;

    @Resource
    private UserService userService;

    @Resource
    private UserConvert userConvert;

    @Resource
    private RoleService roleService;

    @Resource
    private TemplateService templateService;

    @Resource
    private DeviceService deviceService;


    @Resource
    private AuthenticationService authenticationService;

    @Resource
    private UserAuthService userAuthService;

    @Resource
    private VerifyCodeService verifyCodeService;

    @Resource
    private AuthRoleService authRoleService;

    @Resource
    private PermissionService permissionService;

    @Resource
    private AuthRoleConvert authRoleConvert;

    @Resource
    private PermissionConvert permissionConvert;

    @Resource
    private WxLoginService wxLoginService;

    /** 登录编排里调建号的事务方法要走代理 */
    @Lazy
    @Autowired
    private UserAppService self;

    // ==================== 查询 ====================

    public PageResult<UserResp> page(UserPageReq req) {
        UserPageReq r = req == null ? new UserPageReq() : req;
        return userService.page(r.getPageNo(), r.getPageSize(),
            r.getName(), r.getEmail(), r.getTel(), r.getIsAdmin(), r.getAuthRoleId())
            .map(userConvert::toResp);
    }

    public UserResp get(Integer userId) {
        return userConvert.toResp(userService.getBO(userId));
    }

    // ==================== 注册 ====================

    @Transactional
    public UserResp register(UserRegisterReq req) {
        String account = StringUtils.hasText(req.getEmail()) ? req.getEmail() : req.getTel();
        if (!StringUtils.hasText(account)) {
            throw new IllegalArgumentException("邮箱或手机号至少填写一个");
        }
        if (!verifyCodeService.consumeByAccount(account, req.getCode())) {
            throw new IllegalArgumentException("无效验证码");
        }

        UserBO user = userConvert.toBO(req);
        user.setPassword(authenticationService.encryptPassword(req.getPassword()));
        UserBO created = createUserWithDefaults(user);
        return userConvert.toResp(created);
    }

    /**
     * 创建用户并初始化默认资源（角色、模板、虚拟设备）。
     * 供注册、手机号登录自动注册、微信登录自动注册共用。
     */
    @Transactional
    public UserBO createUserWithDefaults(UserBO user) {
        UserBO created = userService.create(user);
        Integer userId = created.getUserId();

        Integer defaultRoleId = roleService.copyDefaultRole(SEED_OWNER_USER_ID, userId);
        templateService.copyTemplates(SEED_OWNER_USER_ID, userId);
        deviceService.registerWebChat(userId, defaultRoleId);

        return created;
    }

    // ==================== 更新 ====================

    @Transactional
    public UserResp update(Integer userId, UserUpdateReq req) {
        UserBO existing = userService.getBO(userId);
        if (existing == null) {
            throw new ResourceNotFoundException("无此用户，更新失败");
        }
        // updateBO 忽略 password，改密码前拿到的仍是库里那份密文
        String storedPassword = existing.getPassword();
        userConvert.updateBO(req, existing);
        if (StringUtils.hasText(req.getPassword())) {
            // 改密码必须先证明知道原密码：登录态被短暂窃取时，这是账号被接管前的最后一道关
            if (!StringUtils.hasText(req.getOldPassword())
                    || !authenticationService.isPasswordValid(req.getOldPassword(), storedPassword)) {
                throw new UserPasswordNotMatchException("原密码不正确");
            }
            existing.setPassword(authenticationService.encryptPassword(req.getPassword()));
        }
        existing.setUserId(userId);
        return userConvert.toResp(userService.update(existing));
    }

    // ==================== 密码重置 ====================

    @Transactional
    public void resetPassword(UserResetPasswordReq req) {
        if (!verifyCodeService.consumeByAccount(req.getEmail(), req.getCode())) {
            throw new IllegalArgumentException("验证码错误或已过期");
        }
        UserBO user = userService.getByEmail(req.getEmail());
        // 不暴露账号是否存在：没有这个账号就当验证码不对
        if (user == null) {
            throw new IllegalArgumentException("验证码错误或已过期");
        }

        UserBO updateUser = new UserBO();
        updateUser.setUserId(user.getUserId());
        updateUser.setPassword(authenticationService.encryptPassword(req.getPassword()));
        userService.update(updateUser);
    }

    // ==================== 登录 ====================

    /** 用户名、邮箱或手机号加密码登录 */
    public LoginResp signIn(String username, String password, String clientIp) {
        return signIn(login(username, password), false, clientIp);
    }

    /** 手机号验证码登录，未注册自动建号 */
    public LoginResp signInByTel(String tel, String code, String clientIp) {
        if (!verifyCodeService.consumeByAccount(tel, code)) {
            throw new IllegalArgumentException("验证码错误或已过期");
        }
        return signIn(self.loginByTel(tel), false, clientIp);
    }

    /** 微信登录，未注册自动建号 */
    public LoginResp signInByWechat(String code, String clientIp) {
        Map<String, String> info = wxLoginService.getWxLoginInfo(code);
        String openId = info.get("openid");
        if (!StringUtils.hasText(openId)) {
            throw new OperationFailedException("获取微信openid失败");
        }
        WechatLogin result = self.loginByWechat(PLATFORM_WECHAT, openId, info.get("unionid"), JsonUtil.toJson(info));
        return signIn(result.user(), result.newUser(), clientIp);
    }

    /** 网页微信扫码登录，未注册自动建号 */
    public LoginResp signInByWechatWeb(String code, String state, String clientIp) {
        WechatIdentity identity = wxLoginService.exchangeWebCode(code, state);
        WechatLogin result = self.loginByWechat(PLATFORM_WECHAT_WEB, identity.openId(), identity.unionId(),
                JsonUtil.toJson(identity));
        return signIn(result.user(), result.newUser(), clientIp);
    }

    /** 记登录信息、签发 token、组装出参 */
    private LoginResp signIn(UserBO user, boolean newUser, String clientIp) {
        userService.recordLogin(user.getUserId(), clientIp);
        StpUtil.login(user.getUserId(), TOKEN_EXPIRE_SECONDS);
        LoginResp resp = buildLoginResp(user.getUserId(), StpUtil.getTokenValue(), newUser);
        if (resp == null) {
            throw new OperationFailedException("登录成功但用户信息加载失败");
        }
        return resp;
    }

    /**
     * 登录口不暴露账号是否存在：账号不存在与密码不对说同一句话，不存在时也拿一份假密文跑一次校验，
     * 耗时差不多；账号被禁用只告诉拿对了密码的人
     */
    public UserBO login(String username, String password) {
        UserBO user = userService.getByUsername(username);
        if (user == null) {
            user = userService.getByEmail(username);
        }
        if (user == null) {
            user = userService.getByTel(username);
        }
        boolean passwordMatches = Boolean.TRUE.equals(
                authenticationService.isPasswordValid(password, user != null ? user.getPassword() : dummyPasswordHash()));
        if (user == null || !passwordMatches) {
            throw new UserPasswordNotMatchException(LOGIN_FAILED);
        }
        userService.requireEnabled(user);
        return user;
    }

    private String dummyPasswordHash() {
        String hash = dummyPasswordHash;
        if (hash == null) {
            hash = authenticationService.encryptPassword(UUID.randomUUID().toString());
            dummyPasswordHash = hash;
        }
        return hash;
    }

    /** 手机号验证码登录，未注册时同事务自动建号并初始化默认资源 */
    @Transactional
    public UserBO loginByTel(String tel) {
        UserBO user = userService.getByTel(tel);
        if (user != null) {
            userService.requireEnabled(user);
            return user;
        }

        String suffix = tel.length() >= 4 ? tel.substring(tel.length() - 4) : tel;
        UserBO createUser = new UserBO();
        createUser.setUsername("tel_" + suffix + "_" + DateUtils.millis() % 1000);
        createUser.setPassword(authenticationService.encryptPassword(UUID.randomUUID().toString()));
        createUser.setName("用户" + suffix);
        createUser.setTel(tel);
        return createUserWithDefaults(createUser);
    }

    /** 微信登录，未注册时同事务建号并落授权记录；同 unionId 已在其他微信应用绑过的复用同一用户并补一条本平台绑定 */
    @Transactional
    public WechatLogin loginByWechat(String platform, String openId, String unionId, String profile) {
        UserAuthBO userAuth = userAuthService.getByOpenIdAndPlatform(openId, platform);
        if (userAuth == null) {
            UserAuthBO sibling = userAuthService.getByUnionId(unionId);
            if (sibling != null) {
                userAuth = userAuthService.create(newUserAuth(sibling.getUserId(), platform, openId, unionId, profile));
            }
        }
        if (userAuth != null) {
            UserBO user = userService.getBO(userAuth.getUserId());
            if (user == null) {
                throw new ResourceNotFoundException("用户不存在");
            }
            userService.requireEnabled(user);
            return new WechatLogin(user, false);
        }

        UserBO createUser = new UserBO();
        createUser.setUsername("wx_" + openId.substring(0, Math.min(10, openId.length())));
        createUser.setPassword(authenticationService.encryptPassword(UUID.randomUUID().toString()));
        createUser.setName("微信用户" + DateUtils.millis() % 10000);
        UserBO created = createUserWithDefaults(createUser);

        userAuthService.create(newUserAuth(created.getUserId(), platform, openId, unionId, profile));

        return new WechatLogin(created, true);
    }

    private static UserAuthBO newUserAuth(Integer userId, String platform, String openId, String unionId, String profile) {
        UserAuthBO auth = new UserAuthBO();
        auth.setUserId(userId);
        auth.setOpenId(openId);
        auth.setUnionId(unionId);
        auth.setPlatform(platform);
        auth.setProfile(profile);
        return auth;
    }

    /** 微信登录结果，newUser 用于让前端区分首次注册与再次登录 */
    public record WechatLogin(UserBO user, boolean newUser) {
    }

    /** 启用或禁用账号；不能禁用自己，禁用后该账号已签发的 token 立即失效 */
    public UserResp changeState(Integer operatorId, Integer userId, String state) {
        if (UserBO.STATE_DISABLED.equals(state) && Objects.equals(operatorId, userId)) {
            throw new IllegalArgumentException("不能禁用当前登录账号");
        }
        UserResp updated = self.updateState(userId, state);
        if (UserBO.STATE_DISABLED.equals(state)) {
            StpUtil.logout(userId);
        }
        return updated;
    }

    /**
     * 启用或禁用账号，state 取 UserBO.STATE_ENABLED / STATE_DISABLED
     */
    @Transactional
    public UserResp updateState(Integer userId, String state) {
        if (!UserBO.STATE_ENABLED.equals(state) && !UserBO.STATE_DISABLED.equals(state)) {
            throw new IllegalArgumentException("账号状态取值不合法");
        }
        // 先确认账号存在：update 里查不到会抛「用户不存在」，与本接口一贯的提示文案不一致
        if (userService.getBO(userId) == null) {
            throw new ResourceNotFoundException("无此用户，更新失败");
        }

        UserBO update = new UserBO();
        update.setUserId(userId);
        update.setState(state);
        return userConvert.toResp(userService.update(update));
    }

    /** 当前登录信息，账号已不存在按未登录处理 */
    public LoginResp currentLogin(Integer userId) {
        LoginResp resp = buildLoginResp(userId, StpUtil.getTokenValue(), false);
        if (resp == null) {
            throw new NotLoginException("用户不存在", StpUtil.getLoginType(), NotLoginException.INVALID_TOKEN);
        }
        return resp;
    }

    public LoginResp buildLoginResp(Integer userId, String token, boolean isNewUser) {
        UserResp user = get(userId);
        if (user == null) {
            return null;
        }

        AuthRoleResp authRoleResp = authRoleConvert.toResp(authRoleService.getBO(user.getAuthRoleId()));
        List<PermissionTreeResp> permissionResp = permissionService.listTreeByUserId(userId).stream()
            .map(permissionConvert::toTreeResp)
            .toList();

        return LoginResp.builder()
            .token(token)
            .expiresIn(TOKEN_EXPIRE_SECONDS)
            .userId(userId)
            .isNewUser(isNewUser)
            .user(user)
            .authRole(authRoleResp)
            .permissions(permissionResp)
            .build();
    }
}
