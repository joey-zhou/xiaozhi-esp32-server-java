package com.xiaozhi.role.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiaozhi.common.CacheHelper;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.role.convert.RoleConvert;
import com.xiaozhi.role.dal.mysql.dataobject.RoleDO;
import com.xiaozhi.role.dal.mysql.mapper.RoleMapper;
import com.xiaozhi.role.domain.Role;
import com.xiaozhi.role.domain.repository.RoleRepository;
import com.xiaozhi.role.domain.vo.AudioConfig;
import com.xiaozhi.role.domain.vo.LlmConfig;
import com.xiaozhi.role.domain.vo.VoiceConfig;
import com.xiaozhi.role.model.RoleProjection;
import com.xiaozhi.support.MybatisPlusTestHelper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 钉住角色查询与「复制默认角色」的不变量：
 * 列表查询必须带 userId + 启用状态 + LIMIT，复制前先把目标用户原有的默认角色降级。
 */
@ExtendWith(MockitoExtension.class)
class RoleServiceImplTest {

    @BeforeAll
    static void initTableInfo() {
        MybatisPlusTestHelper.initTableInfo(RoleDO.class);
    }

    @Mock
    private RoleMapper roleMapper;

    @Mock
    private RoleRepository roleRepository;

    @Mock
    private RoleConvert roleConvert;

    @Mock
    private CacheManager cacheManager;

    @Mock
    private CacheHelper cacheHelper;

    @InjectMocks
    private RoleServiceImpl roleService;

    @Test
    void listBOReturnsEmptyWhenInputInvalid() {
        assertThat(roleService.listBO(null, 5)).isEmpty();
        assertThat(roleService.listBO(1, 0)).isEmpty();

        verifyNoInteractions(roleMapper, roleConvert);
    }

    @Test
    void listBOQueriesEnabledRolesOfUserWithLimit() {
        RoleDO roleDO = newRoleDO(1);
        RoleBO roleBO = newRoleBO(1);

        when(roleMapper.selectList(any(LambdaQueryWrapper.class))).thenReturn(List.of(roleDO));
        when(roleConvert.toBO(roleDO)).thenReturn(roleBO);

        List<RoleBO> result = roleService.listBO(7, 3);

        assertThat(result).containsExactly(roleBO);

        ArgumentCaptor<LambdaQueryWrapper<RoleDO>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(roleMapper).selectList(captor.capture());
        assertThat(captor.getValue().getTargetSql())
            .contains("userId =")
            .contains("state =")
            .contains("LIMIT 3");
        assertThat(captor.getValue().getParamNameValuePairs().values()).containsExactlyInAnyOrder(7, "1");
    }

    @Test
    void pageReturnsMapperResult() {
        RoleProjection first = newRoleProjection(10);
        RoleProjection second = newRoleProjection(11);

        Page<RoleProjection> page = new Page<>(2, 5);
        page.setRecords(List.of(first, second));
        page.setTotal(8);

        when(roleMapper.selectPage(any(Page.class), isNull(), isNull(), isNull(), isNull(), eq(7))).thenReturn(page);

        PageResult<RoleProjection> result = roleService.page(2, 5, null, null, null, null, 7);

        assertThat(result.getList()).containsExactly(first, second);
        assertThat(result.getTotal()).isEqualTo(8);
        assertThat(result.getPageNo()).isEqualTo(2);
        assertThat(result.getPageSize()).isEqualTo(5);
        verifyNoInteractions(roleConvert);
    }

    @Test
    void getDefaultOrFirstBOReturnsMappedRole() {
        RoleDO roleDO = newRoleDO(9);
        RoleBO roleBO = newRoleBO(9);

        when(roleMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(roleDO);
        when(roleConvert.toBO(roleDO)).thenReturn(roleBO);

        RoleBO result = roleService.getDefaultOrFirstBO(7);

        assertThat(result).isSameAs(roleBO);
    }

    @Test
    void copyDefaultRoleSavesACopyForTargetUserThroughTheRepository() {
        RoleDO sourceRow = newRoleDO(1);
        Role source = new Role(1, 10, "avatar/seed.png", "小智", "你是小智", RoleBO.STATE_ENABLED, true, 90,
            new LlmConfig(5, 0.5, 0.8), VoiceConfig.defaults(), AudioConfig.defaults(), null, null);

        when(roleMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(sourceRow);
        when(roleRepository.findById(1)).thenReturn(Optional.of(source));
        doAnswer(invocation -> {
            invocation.<Role>getArgument(0).assignId(22);
            return null;
        }).when(roleRepository).save(any(Role.class));

        Integer result = roleService.copyDefaultRole(10, 20);

        assertThat(result).isEqualTo(22);
        ArgumentCaptor<Role> saved = ArgumentCaptor.forClass(Role.class);
        verify(roleRepository).save(saved.capture());
        Role copied = saved.getValue();
        assertThat(copied.getUserId()).isEqualTo(20);
        assertThat(copied.getRoleName()).isEqualTo("小智");
        assertThat(copied.getRoleDesc()).isEqualTo("你是小智");
        assertThat(copied.getLlmConfig().modelId()).isEqualTo(5);
        assertThat(copied.getInactiveTimeoutSeconds()).isEqualTo(90);
        // 设为默认交给仓储：目标用户原有的默认角色由仓储统一降级，这里不另写一份
        assertThat(copied.isDefault()).isTrue();
        verify(roleMapper, never()).insert(any(RoleDO.class));
        verify(roleMapper, never()).update(any(), any());
    }

    @Test
    void copyDefaultRoleThrowsWhenSourceRoleMissing() {
        when(roleMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(null);

        assertThatThrownBy(() -> roleService.copyDefaultRole(10, 20))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("默认角色模板不存在");
    }

    @Test
    void copyDefaultRoleThrowsWhenInsertedRoleIdMissing() {
        Role source = new Role(1, 10, null, "小智", null, RoleBO.STATE_ENABLED, true, null,
            null, null, null, null, null);
        when(roleMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(newRoleDO(1));
        when(roleRepository.findById(1)).thenReturn(Optional.of(source));

        assertThatThrownBy(() -> roleService.copyDefaultRole(10, 20))
            .isInstanceOf(OperationFailedException.class)
            .hasMessage("复制默认角色失败");
    }

    private static RoleDO newRoleDO(Integer roleId) {
        RoleDO roleDO = new RoleDO();
        roleDO.setRoleId(roleId);
        return roleDO;
    }

    private static RoleBO newRoleBO(Integer roleId) {
        RoleBO roleBO = new RoleBO();
        roleBO.setRoleId(roleId);
        return roleBO;
    }

    private static RoleProjection newRoleProjection(Integer roleId) {
        RoleProjection projection = new RoleProjection();
        projection.setRoleId(roleId);
        return projection;
    }
}
