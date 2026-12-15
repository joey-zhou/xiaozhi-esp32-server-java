package com.xiaozhi.agent;

import com.xiaozhi.common.model.req.AgentOptionReq;
import com.xiaozhi.common.model.req.BasePageReq;
import com.xiaozhi.common.model.resp.AgentOptionResp;
import com.xiaozhi.server.web.BaseController;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.xiaozhi.agent.convert.AgentConvert;
import com.xiaozhi.agent.service.AgentService;
import com.xiaozhi.common.model.req.AgentPageReq;
import com.xiaozhi.common.model.resp.AgentResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.common.web.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 智能体管理
 * 
 * @author Joey
 */
@RestController
@RequestMapping("/api/agent")
@Tag(name = "智能体管理", description = "Coze、Dify智能体相关操作")
public class AgentController extends BaseController {

    @Resource
    private AgentService agentService;

    @Resource
    private AgentConvert agentConvert;

    /**
     * 查询智能体列表
     *
     * @param req 查询条件
     * @return 智能体列表
     */
    @GetMapping("")
    @ResponseBody
    @SaCheckPermission("system:config:agent:api:list")
    @Operation(summary = "根据条件查询智能体", description = "返回智能体列表信息，会自动查询平台当前存在的智能体并同步本地配置")
    public ApiResponse<PageResult<AgentResp>> list(@Valid AgentPageReq req) {
        return ApiResponse.success(agentService
            .page(req.getPageNo(), req.getPageSize(), req.getProvider(), req.getAgentName(), CurrentUser.id())
            .map(agentConvert::toResp));
    }

    @GetMapping("/options")
    @ResponseBody
    @SaCheckPermission("system:config:agent:api:list")
    @Operation(summary = "智能体选项", description = "角色选模型用；与列表一样会先同步平台上的智能体")
    public ApiResponse<List<AgentOptionResp>> options(@Valid AgentOptionReq req) {
        return ApiResponse.success(agentService
            .page(1, BasePageReq.MAX_PAGE_SIZE, req.getProvider(), null, CurrentUser.id())
            .getList().stream().map(agentConvert::toOptionResp).toList());
    }
}
