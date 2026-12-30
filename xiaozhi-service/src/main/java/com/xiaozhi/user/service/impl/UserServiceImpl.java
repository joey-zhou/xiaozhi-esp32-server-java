package com.xiaozhi.user.service.impl;

import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.utils.DateUtils;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiaozhi.common.CacheHelper;
import com.xiaozhi.common.config.CacheNames;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.exception.UnauthorizedException;
import com.xiaozhi.common.model.bo.UserBO;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.user.convert.UserConvert;
import com.xiaozhi.user.dal.mysql.dataobject.UserDO;
import com.xiaozhi.user.dal.mysql.mapper.UserMapper;
import com.xiaozhi.user.model.UserProjection;
import com.xiaozhi.user.service.UserService;
import com.xiaozhi.user.support.UserCacheKeys;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class UserServiceImpl implements UserService {

    private static final Integer DEFAULT_AUTH_ROLE_ID = 2;

    @Resource
    private UserMapper userMapper;

    @Resource
    private UserConvert userConvert;

    @Resource
    private CacheManager cacheManager;

    // 自注入以走 getBO 的缓存：Sa-Token 每次权限判定都要问一次是不是管理员
    @Lazy
    @Autowired
    private UserService self;

    @Override
    public PageResult<UserProjection> page(int pageNo, int pageSize, String name, String email,
                                           String tel, String isAdmin, Integer authRoleId) {
        Page<UserProjection> page = new Page<>(pageNo, pageSize);
        IPage<UserProjection> result = userMapper.selectPage(page, name, email, tel, isAdmin, authRoleId);
        return new PageResult<>(
            result.getRecords(),
            result.getTotal(),
            Math.toIntExact(result.getCurrent()),
            Math.toIntExact(result.getSize())
        );
    }

    @Override
    @Cacheable(value = CacheNames.USER, key = "T(com.xiaozhi.user.support.UserCacheKeys).of(#userId)", condition = "#userId != null",
        unless = "#result == null")
    public UserBO getBO(Integer userId) {
        if (userId == null) {
            return null;
        }
        return userConvert.toBO(userMapper.selectById(userId));
    }

    @Override
    public boolean isAdmin(Integer userId) {
        if (userId == null) {
            return false;
        }
        UserBO user = self.getBO(userId);
        return user != null && UserBO.ADMIN_YES.equals(user.getIsAdmin());
    }

    @Override
    public UserBO getByUsername(String username) {
        if (!StringUtils.hasText(username)) {
            return null;
        }
        return userConvert.toBO(userMapper.selectOne(new LambdaQueryWrapper<UserDO>()
            .eq(UserDO::getUsername, username)
            .last("LIMIT 1")));
    }

    @Override
    public UserBO getByEmail(String email) {
        if (!StringUtils.hasText(email)) {
            return null;
        }
        return userConvert.toBO(userMapper.selectOne(new LambdaQueryWrapper<UserDO>()
            .eq(UserDO::getEmail, email)
            .last("LIMIT 1")));
    }

    @Override
    public UserBO getByTel(String tel) {
        if (!StringUtils.hasText(tel)) {
            return null;
        }
        return userConvert.toBO(userMapper.selectOne(new LambdaQueryWrapper<UserDO>()
            .eq(UserDO::getTel, tel)
            .last("LIMIT 1")));
    }

    @Override
    @Transactional
    public UserBO create(UserBO user) {
        if (user == null || !StringUtils.hasText(user.getUsername()) || !StringUtils.hasText(user.getPassword())) {
            throw new IllegalArgumentException("用户信息不完整");
        }
        if (getByUsername(user.getUsername()) != null) {
            throw new IllegalArgumentException("用户名已存在");
        }
        if (StringUtils.hasText(user.getEmail()) && getByEmail(user.getEmail()) != null) {
            throw new IllegalArgumentException("邮箱已注册");
        }
        if (StringUtils.hasText(user.getTel()) && getByTel(user.getTel()) != null) {
            throw new IllegalArgumentException("手机号已注册");
        }

        UserDO userDO = userConvert.toDO(user);
        userDO.setUserId(null);
        if (!StringUtils.hasText(userDO.getState())) {
            userDO.setState(UserBO.STATE_ENABLED);
        }
        if (!StringUtils.hasText(userDO.getIsAdmin())) {
            userDO.setIsAdmin(UserBO.ADMIN_NO);
        }
        if (userDO.getAuthRoleId() == null) {
            // sys_user.authRoleId 存的是后台权限角色，不是对话 persona。
            userDO.setAuthRoleId(DEFAULT_AUTH_ROLE_ID);
        }
        if (userMapper.insert(userDO) <= 0) {
            throw new OperationFailedException("创建用户失败");
        }

        UserBO result = userConvert.toBO(userMapper.selectById(userDO.getUserId()));
        if (result == null) {
            throw new OperationFailedException("创建用户失败");
        }
        return result;
    }

    @Override
    @Transactional
    public UserBO update(UserBO user) {
        if (user == null || user.getUserId() == null) {
            throw new IllegalArgumentException("用户信息不完整");
        }

        UserDO existing = userMapper.selectById(user.getUserId());
        if (existing == null) {
            throw new ResourceNotFoundException("用户不存在");
        }
        if (StringUtils.hasText(user.getUsername()) && !user.getUsername().equals(existing.getUsername())) {
            UserBO usernameOwner = getByUsername(user.getUsername());
            if (usernameOwner != null && !usernameOwner.getUserId().equals(user.getUserId())) {
                throw new IllegalArgumentException("用户名已存在");
            }
        }
        if (StringUtils.hasText(user.getEmail()) && !user.getEmail().equals(existing.getEmail())) {
            UserBO emailOwner = getByEmail(user.getEmail());
            if (emailOwner != null && !emailOwner.getUserId().equals(user.getUserId())) {
                throw new IllegalArgumentException("邮箱已注册");
            }
        }
        if (StringUtils.hasText(user.getTel()) && !user.getTel().equals(existing.getTel())) {
            UserBO telOwner = getByTel(user.getTel());
            if (telOwner != null && !telOwner.getUserId().equals(user.getUserId())) {
                throw new IllegalArgumentException("手机号已注册");
            }
        }

        // 只写本次带了值的列：把读到的整行写回去，会盖掉这期间别处做的禁用、改密与登录记录
        UserDO changes = new UserDO();
        userConvert.updateDO(user, changes);
        changes.setUserId(user.getUserId());
        if (userMapper.updateById(changes) <= 0) {
            throw new OperationFailedException("更新用户失败");
        }
        // 不用 @CacheEvict：缓存是事务感知的，注解那次淘汰要等提交后才生效，
        // 同一个事务里写完紧接着 getBO 会读到旧值，接口返回给前端的就是改动前的资料
        CacheHelper.evictNow(cacheManager.getCache(CacheNames.USER), UserCacheKeys.of(user.getUserId()));
        // 出参是「库里那行 + 本次改动」，updateTime 取自动填充刚写的值，调用方拿完整资料不必再查一次用户表
        userConvert.updateDO(user, existing);
        existing.setUpdateTime(changes.getUpdateTime());
        return userConvert.toBO(existing);
    }

    @Override
    public void recordLogin(Integer userId, String loginIp) {
        userMapper.update(null, new LambdaUpdateWrapper<UserDO>()
            .set(UserDO::getLoginTime, DateUtils.now())
            .set(UserDO::getLoginIp, loginIp)
            .eq(UserDO::getUserId, userId));
        CacheHelper.evictNow(cacheManager.getCache(CacheNames.USER), UserCacheKeys.of(userId));
    }

    @Override
    public void requireEnabled(UserBO user) {
        if (user != null && UserBO.STATE_DISABLED.equals(user.getState())) {
            throw new UnauthorizedException("账号已被禁用");
        }
    }

    @Override
    public void requireUnregistered(String tel, String email, String username) {
        boolean taken = (StringUtils.hasText(tel) && getByTel(tel) != null)
                || (StringUtils.hasText(email) && getByEmail(email) != null)
                || (StringUtils.hasText(username) && getByUsername(username) != null);
        if (taken) {
            throw new IllegalStateException("该手机号、邮箱或用户名已被注册");
        }
    }

    @Override
    public long countStoredPathsWithPrefix(String prefix) {
        if (!StringUtils.hasText(prefix)) {
            return 0;
        }
        return userMapper.selectCount(new LambdaQueryWrapper<UserDO>().likeRight(UserDO::getAvatar, prefix));
    }
}
