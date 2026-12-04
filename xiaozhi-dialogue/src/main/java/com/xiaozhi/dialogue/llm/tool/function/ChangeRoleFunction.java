package com.xiaozhi.dialogue.llm.tool.function;

import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.ai.llm.tool.XiaozhiToolMetadata;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.role.service.RoleService;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import lombok.extern.slf4j.Slf4j;
/**
 * 通过语音切换角色函数
 */
@Component
@Slf4j
public class ChangeRoleFunction implements ToolsGlobalRegistry.GlobalFunction {
    private static final String TOOL_NAME = "change_role";
    @Resource
    private RoleService roleService;
    @Resource
    private DeviceService deviceService;
    @Resource
    private SessionManager sessionManager;

    @Override
    public ToolCallback getFunctionCallTool(ToolSession toolSession) {
        ChatSession chatSession = sessionManager.getSession(toolSession.getSessionId());
        if (chatSession == null) {
            return null;
        }
        DeviceBO device = chatSession.getDevice();
        if (device == null || device.getUserId() == null) {
            return null;
        }
        String deviceId = device.getDeviceId();
        List<RoleBO> roleList = roleService.listBO(device.getUserId(), 5);
        if (roleList.size() <= 1) {
            return null;
        }
        return FunctionToolCallback
                .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> {
                    String roleName = params.get("roleName");
                    Optional<RoleBO> changedRole = roleList.stream()
                            .filter(role -> role.getRoleName().equals(roleName))
                            .findFirst();
                    if (changedRole.isEmpty()) {
                        return "角色切换失败, 没有对应角色哦";
                    }
                    try {
                        deviceService.bindRole(deviceId, changedRole.get().getRoleId());
                        return "角色已切换至" + roleName;
                    } catch (Exception e) {
                        log.error("切换角色失败: {} - SessionId: {}", roleName, toolSession.getSessionId(), e);
                        return "角色切换异常";
                    }
                })
                .toolMetadata(new XiaozhiToolMetadata(true))
                .description("当用户想切换角色/助手名字时调用,可选的角色名称列表：" + getRoleList(roleList)
                        + ". 调用前需要先把所有角色名称告知用户,用户告诉你角色名称进行切换.")
                .inputSchema("""
                    {
                        "type": "object",
                        "properties": {
                            "roleName": {
                                "type": "string",
                                "description": "要切换的角色名称"
                            }
                        },
                        "required": ["roleName"]
                    }
                """)
                .inputType(Map.class)
                .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
                .build();
    }

    public String getRoleList(List<RoleBO> roleList){
        return roleList.stream().map(RoleBO::getRoleName).collect(Collectors.joining(", "));
    }

    @Override
    public String getToolName() {
        return TOOL_NAME;
    }

    @Override
    public String getToolDescription() {
        return "切换角色";
    }
}
