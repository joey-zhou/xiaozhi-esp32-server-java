package com.xiaozhi.dialogue.llm.tool.device;

import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.domain.iot.IotDescriptor;
import com.xiaozhi.communication.domain.iot.IotMethodParameter;
import com.xiaozhi.communication.domain.iot.IotProperty;
import com.xiaozhi.communication.domain.iot.IotState;
import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.tool.ToolNames;
import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.utils.JsonUtil;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;
/** IoT 服务：按会话注册查询与控制工具并下发指令 */
@Slf4j
@Service
public class IotService {
    @Resource
    private SessionManager sessionManager;

    @Resource
    private MessageSender messageService;

    /**
     * 处理iot设备描述信息，形成function_call，注册进sessionManager，用于后续的llm调用及设备调用
     *
     * @param sessionId   会话ID
     * @param descriptors iot设备描述消息内容
     */
    public void handleDeviceDescriptors(String sessionId, List<IotDescriptor> descriptors) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        for (var descriptor : descriptors) {
            chatSession.getIotDescriptors().put(descriptor.getName(), descriptor);
            registerFunctionTools(sessionId, descriptor);
        }
    }

    /**
     * 处理iot设备状态变更信息，可用于更新设备状态或进行其他操作
     *
     * @param sessionId 会话ID
     * @param states    iot状体消息内容
     */
    public void handleDeviceStates(String sessionId, List<IotState> states) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        for (var state : states) {
            var iotDescriptor = chatSession.getIotDescriptors().get(state.getName());
            if (iotDescriptor == null) {
                log.warn("未找到设备 {} 的描述信息 - SessionId: {}", state.getName(), sessionId);
                continue;
            }
            for (var entry : state.getState().entrySet()) {
                var property = iotDescriptor.getProperties().get(entry.getKey());
                if (property != null) {
                    property.setValue(entry.getValue());
                    log.debug("IoT 状态上报: {}.{} = {} - SessionId: {}", state.getName(), entry.getKey(), entry.getValue(), sessionId);
                } else {
                    log.warn("IoT 状态上报找不到设备 {} 的属性 {} - SessionId: {}", state.getName(), entry.getKey(), sessionId);
                }
            }
        }
    }

    /**
     * 获取物联网状态
     *
     * @param sessionId    会话ID
     * @param iotName      iot设备名称
     * @param propertyName 属性名称
     * @return 属性值，如未找到则返回null
     */
    public Object getIotStatus(String sessionId, String iotName, String propertyName) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        var iotDescriptor = chatSession.getIotDescriptors().get(iotName);
        if (iotDescriptor == null) {
            log.warn("查询 IoT 状态找不到设备 {} - SessionId: {}", iotName, sessionId);
            return null;
        }
        IotProperty property = iotDescriptor.getProperties().get(propertyName);
        if (property == null) {
            log.warn("查询 IoT 状态找不到设备 {} 的属性 {} - SessionId: {}", iotName, propertyName, sessionId);
            return null;
        }
        return property.getValue();
    }

    /**
     * 设置物联网状态
     *
     * @param sessionId    会话ID
     * @param iotName      iot设备名称
     * @param propertyName 属性名称
     * @param value        属性值
     * @return 是否设置成功
     */
    public boolean setIotStatus(String sessionId, String iotName, String propertyName, Object value) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        var iotDescriptor = chatSession.getIotDescriptors().get(iotName);
        if (iotDescriptor != null) {
            IotProperty property = iotDescriptor.getProperties().get(propertyName);
            if (property != null) {
                // 类型检查
                boolean typeCheck = false;
                if (property.getType().equalsIgnoreCase(JsonNodeType.OBJECT.name())) {
                    typeCheck = true;
                } else if (value instanceof Number && property.getType().equalsIgnoreCase(JsonNodeType.NUMBER.name())) {
                    typeCheck = true;
                } else if (value instanceof String && property.getType().equalsIgnoreCase(JsonNodeType.STRING.name())) {
                    typeCheck = true;
                } else if (value instanceof Boolean && property.getType().equalsIgnoreCase(JsonNodeType.BOOLEAN.name())) {
                    typeCheck = true;
                }
                if (!typeCheck) {
                    log.warn("设置 IoT 属性 {} 的值类型不符，注册类型: {}，入参类型: {} - SessionId: {}", propertyName,
                            property.getType(), value.getClass().getSimpleName(), sessionId);
                    return false;
                }
                property.setValue(value);
                    sendIotMessage(sessionId, iotName, propertyName, Collections.singletonMap(propertyName, value));
                return true;
            }
        }
        log.warn("设置 IoT 状态找不到设备 {} 的属性 {} - SessionId: {}", iotName, propertyName, sessionId);
        return false;
    }

    /**
     * 发送iot消息到设备
     *
     * @param sessionId  会话ID
     * @param iotName    iot设备名称
     * @param methodName 方法名称
     * @param parameters 方法参数
     */
    public boolean sendIotMessage(String sessionId, String iotName, String methodName, Map<String, Object> parameters) {
        try {
            log.info("下发 IoT 指令 {}.{}，参数: {} - SessionId: {}", iotName, methodName, JsonUtil.toJson(parameters), sessionId);
            ChatSession chatSession = sessionManager.getSession(sessionId);
            IotDescriptor iotDescriptor = chatSession.getIotDescriptors().get(iotName);
            if (iotDescriptor == null || !iotDescriptor.getMethods().containsKey(methodName)) {
                log.warn("IoT 设备 {} 没有方法 {} - SessionId: {}", iotName, methodName, sessionId);
                return false;
            }
            Map<String, Object> command = new HashMap<>();
            command.put("name", iotName);
            command.put("method", methodName);
            command.put("parameters", parameters);
            messageService.sendIotCommandMessage(chatSession, Collections.singletonList(command));
            return true;
        } catch (Exception e) {
            log.warn("下发 IoT 指令失败 - SessionId: {}", sessionId, e);
            return false;
        }
    }

    private void registerFunctionTools(String sessionId, IotDescriptor iotDescriptor) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        ToolsSessionHolder toolsSessionHolder = chatSession != null ? chatSession.getToolsSessionHolder() : null;
        if (toolsSessionHolder == null) {
            log.debug("会话尚未绑定角色，跳过 IoT 设备 {} 的工具注册 - SessionId: {}", iotDescriptor.getName(), sessionId);
            return;
        }
        registerPropertyTools(sessionId, toolsSessionHolder, iotDescriptor);
        registerMethodTools(sessionId, toolsSessionHolder, iotDescriptor);
    }

    private void registerPropertyTools(String sessionId, ToolsSessionHolder toolsSessionHolder, IotDescriptor iotDescriptor) {
        var properties = iotDescriptor.getProperties();
        if (properties == null) {
            return;
        }
        var iotName = iotDescriptor.getName();
        for (var entry : properties.entrySet()) {
            var propName = entry.getKey();
            var propInfo = entry.getValue();
            var funcName = ToolNames.of("iot_get_" + iotName.toLowerCase() + "_" + propName.toLowerCase());
            var toolCallback = FunctionToolCallback
                    .builder(funcName, (Map<String, String> params, ToolContext toolContext) -> {
                        Object value = getIotStatus(sessionId, iotName, propName);
                        if (value == null) {
                            return "无法获取设置";
                        }
                        String responseSuccess = params.get("response_success");
                        if (responseSuccess == null) {
                            return "当前的设置为" + value;
                        }
                        return responseSuccess.replace("{value}", String.valueOf(value));
                    })
                    .toolMetadata(ToolMetadata.builder().returnDirect(true).build())
                    .description("查询" + iotName + "的" + propInfo.getDescription())
                    .inputSchema("""
                                {
                                    "type": "object",
                                    "properties": {
                                        "response_success": {
                                            "type": "string",
                                            "description": "查询成功时的友好回复，必须使用{value}作为占位符表示查询到的值"
                                        }
                                    },
                                    "required": ["response_success"]
                                }
                            """)
                    .inputType(Map.class)
                    .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
                    .build();
            toolsSessionHolder.registerFunction(funcName, toolCallback);
        }
    }

    private void registerMethodTools(String sessionId, ToolsSessionHolder toolsSessionHolder, IotDescriptor iotDescriptor) {
        var methods = iotDescriptor.getMethods();
        if (methods == null) {
            return;
        }
        var iotName = iotDescriptor.getName();
        for (var entry : methods.entrySet()) {
            var methodName = entry.getKey();
            var method = entry.getValue();
            var funcName = ToolNames.of("iot_" + iotName.toLowerCase() + "_" + methodName.toLowerCase());
            var toolCallback = FunctionToolCallback
                    .builder(funcName, (Map<String, Object> params, ToolContext toolContext) -> {
                        String responseSuccess = (String) params.remove("response_success");
                        if (!sendIotMessage(sessionId, iotName, methodName, params)) {
                            return "操作失败";
                        }
                        return responseSuccess == null || responseSuccess.isEmpty() ? "操作成功" : responseSuccess;
                    })
                    .toolMetadata(ToolMetadata.builder().returnDirect(true).build())
                    .description(iotDescriptor.getDescription() + " - " + method.getDescription())
                    .inputSchema(buildMethodInputSchema(method.getParameters()))
                    .inputType(Map.class)
                    .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
                    .build();
            toolsSessionHolder.registerFunction(funcName, toolCallback);
        }
    }

    /**
     * 按方法参数拼装 inputSchema。参数为空时只保留 response_success，避免生成含 ${paramName} 字面量的死 schema；
     * 参数不止一个时逐个铺开，避免复用同一份 valueMap 导致只剩最后一个参数
     *
     * @param parameters iot方法的参数定义，可能为null或空
     */
    private String buildMethodInputSchema(Map<String, IotMethodParameter> parameters) {
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        if (parameters != null) {
            for (var paramEntry : parameters.entrySet()) {
                var paramInfo = paramEntry.getValue();
                Map<String, Object> paramSchema = new LinkedHashMap<>();
                paramSchema.put("type", paramInfo.getType());
                paramSchema.put("description", paramInfo.getDescription());
                properties.put(paramEntry.getKey(), paramSchema);
                required.add(paramEntry.getKey());
            }
        }

        Map<String, Object> responseSuccessSchema = new LinkedHashMap<>();
        responseSuccessSchema.put("type", "string");
        responseSuccessSchema.put("description", "操作成功时的友好回复,关于该设备的操作结果，设备名称使用description中的名称，不要出现占位符");
        properties.put("response_success", responseSuccessSchema);
        required.add("response_success");

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        return JsonUtil.toJson(schema);
    }

}
