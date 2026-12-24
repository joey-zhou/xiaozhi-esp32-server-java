package com.xiaozhi.userauth.service;

import com.xiaozhi.common.model.bo.UserAuthBO;

public interface UserAuthService {

    UserAuthBO getByOpenIdAndPlatform(String openId, String platform);

    UserAuthBO getByUserIdAndPlatform(Integer userId, String platform);

    /** 同一开放平台下各应用共用的 unionId，找任意一条绑定；空值返回 null */
    UserAuthBO getByUnionId(String unionId);

    UserAuthBO create(UserAuthBO userAuth);

    void update(UserAuthBO userAuth);

    void deleteById(Long id);
}
