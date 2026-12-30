package com.xiaozhi.role;

import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.req.BasePageReq;
import com.xiaozhi.common.model.req.RoleCreateReq;
import com.xiaozhi.common.model.req.RolePageReq;
import com.xiaozhi.common.model.req.RoleUpdateReq;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.model.resp.RoleOptionResp;
import com.xiaozhi.common.model.resp.RoleResp;
import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.mcptoolexclude.service.McpToolExcludeService;
import com.xiaozhi.message.service.ConversationService;
import com.xiaozhi.role.convert.RoleConvert;
import com.xiaozhi.role.domain.Role;
import com.xiaozhi.role.domain.repository.RoleRepository;
import com.xiaozhi.role.domain.vo.AudioConfig;
import com.xiaozhi.role.domain.vo.LlmConfig;
import com.xiaozhi.role.domain.vo.VoiceConfig;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.summary.service.SummaryService;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 角色领域应用服务。
 * <p>
 * 职责：编排 Controller → Domain Service 之间的流程，包括：
 * <ul>
 *   <li>Req/Resp ↔ BO 转换</li>
 *   <li>Req/Resp 转换与业务编排</li>
 * </ul>
 */
@Service
public class RoleAppService {

    @Resource
    private RoleService roleService;

    @Resource
    private RoleRepository roleRepository;

    @Resource
    private RoleConvert roleConvert;

    @Resource
    private DeviceService deviceService;

    @Resource
    private SummaryService summaryService;

    @Resource
    private ConversationService conversationService;

    @Resource
    private McpToolExcludeService mcpToolExcludeService;

    public PageResult<RoleResp> page(RolePageReq req, Integer userId) {
        RolePageReq r = req == null ? new RolePageReq() : req;
        return roleService.page(r.getPageNo(), r.getPageSize(),
                r.getRoleId(), r.getRoleName(), r.getIsDefault(), r.getState(), userId)
            .map(roleConvert::toResp);
    }

    /** 选项与分页同一个查询、同样按用户过滤，一次最多取一页的上限 */
    public List<RoleOptionResp> options(Integer userId) {
        return roleService.page(1, BasePageReq.MAX_PAGE_SIZE, null, null, null, null, userId)
            .getList().stream().map(roleConvert::toOptionResp).toList();
    }

    @Transactional
    public RoleResp create(RoleCreateReq req, Integer userId) {
        Role role = Role.newRole(userId, req.getRoleName(), req.getRoleDesc(), req.getAvatar(),
                new LlmConfig(req.getModelId(), req.getTemperature(), req.getTopP()),
                new VoiceConfig(req.getTtsId(), req.getSttId(), req.getVoiceName(), req.getTtsPitch(), req.getTtsSpeed(), req.getSttHotwords()),
                new AudioConfig(req.getVadEnergyTh(), req.getVadSpeechTh(), req.getVadSilenceTh(), req.getVadSilenceMs()),
                RoleBO.DEFAULT_YES.equals(req.getIsDefault()),
                req.getInactiveTimeoutSeconds());
        roleRepository.save(role);
        replaceExcludedTools(role.getRoleId(), req.getExcludeTools());

        return roleConvert.toResp(role);
    }

    @Transactional
    public RoleResp update(Integer roleId, RoleUpdateReq req) {
        Role role = roleRepository.findById(roleId)
                .orElseThrow(() -> new ResourceNotFoundException("角色不存在或无权访问"));

        role.update(req.getRoleName(), req.getRoleDesc(), req.getAvatar(),
                new LlmConfig(req.getModelId(), req.getTemperature(), req.getTopP()),
                new VoiceConfig(req.getTtsId(), req.getSttId(), req.getVoiceName(), req.getTtsPitch(), req.getTtsSpeed(), req.getSttHotwords()),
                new AudioConfig(req.getVadEnergyTh(), req.getVadSpeechTh(), req.getVadSilenceTh(), req.getVadSilenceMs()),
                req.getIsDefault() == null ? null : RoleBO.DEFAULT_YES.equals(req.getIsDefault()),
                req.getInactiveTimeoutSeconds());
        
        if (RoleBO.STATE_ENABLED.equals(req.getState())) {
            role.enable();
        } else if (RoleBO.STATE_DISABLED.equals(req.getState())) {
            role.disable();
        }
        roleRepository.save(role);
        replaceExcludedTools(roleId, req.getExcludeTools());

        return roleConvert.toResp(role);
    }

    /** 工具选择随角色一起存，一次提交要么都成要么都不成；null 表示这次没改 */
    private void replaceExcludedTools(Integer roleId, List<String> excludeTools) {
        if (excludeTools != null) {
            mcpToolExcludeService.batchSetRoleExcludeTools(roleId, excludeTools, null);
        }
    }


    /**
     * 删除角色。sys_device.roleId 上没有外键，硬删会留下悬空引用，绑定该角色的设备之后每次接入都会失败，
     * 因此仍有设备绑定时拒绝删除。
     * <p>
     * 改绑到别的角色的设备在这个角色下还留着对话摘要，换回来时接着用；角色删了就再也换不回来，一并删掉。
     * 网页聊天会话没有角色就续不上，连同会话消息一并删；设备消息是设备的历史，保留。
     */
    @Transactional
    public void delete(Integer roleId) {
        long boundDevices = countBoundDevices(roleId);
        if (boundDevices > 0) {
            throw new IllegalStateException("该角色仍绑定 " + boundDevices + " 台设备，请先将设备改绑到其他角色");
        }
        roleRepository.delete(roleId);
        summaryService.deleteByRoleId(roleId);
        conversationService.deleteByRole(roleId);
    }

    private long countBoundDevices(Integer roleId) {
        Long total = deviceService.page(1, 1, null, null, null, null, roleId, null).getTotal();
        return total == null ? 0 : total;
    }
}
