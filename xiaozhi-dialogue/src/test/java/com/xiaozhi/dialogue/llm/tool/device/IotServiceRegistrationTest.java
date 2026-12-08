package com.xiaozhi.dialogue.llm.tool.device;

import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.domain.iot.IotDescriptor;
import com.xiaozhi.communication.domain.iot.IotMethod;
import com.xiaozhi.communication.domain.iot.IotMethodParameter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * IoT descriptor 缺字段（properties/methods/parameters 为 null）时，工具注册要能跳过缺失部分而不是整体 NPE；
 * 无参方法生成的 schema 不能残留未替换的 ${paramName} 占位符；多参方法要保留全部参数，不能互相覆盖。
 */
class IotServiceRegistrationTest {

    private final IotService iotService = new IotService();

    @Test
    void descriptorWithoutPropertiesAndMethodsDoesNotThrow() {
        IotDescriptor descriptor = new IotDescriptor();
        descriptor.setName("Speaker");
        descriptor.setDescription("扬声器");
        // properties、methods 都不设置，模拟设备只上报了 name/description 的 fuzz 报文

        ToolsSessionHolder holder = new ToolsSessionHolder("s1", null, null);
        invokeRegister("registerPropertyTools", holder, descriptor);
        invokeRegister("registerMethodTools", holder, descriptor);
        // 不抛异常即符合预期
    }

    @Test
    void noParamMethodSchemaHasNoPlaceholderLiteral() {
        IotDescriptor descriptor = new IotDescriptor();
        descriptor.setName("Speaker");
        descriptor.setDescription("扬声器");
        IotMethod method = new IotMethod();
        method.setDescription("静音");
        // parameters 不设置，模拟无参方法
        Map<String, IotMethod> methods = new LinkedHashMap<>();
        methods.put("Mute", method);
        descriptor.setMethods(methods);

        ToolsSessionHolder holder = new ToolsSessionHolder("s1", null, null);
        invokeRegister("registerMethodTools", holder, descriptor);

        String schema = holder.getFunction("iot_speaker_mute").getToolDefinition().inputSchema();
        assertThat(schema).doesNotContain("${");
        assertThat(schema).contains("response_success");
    }

    /** 设备上报的名字带空格时生成的函数名要合法，否则模型接口会把整轮请求判成 400 */
    @Test
    void namesWithSpacesBecomeValidFunctionNames() {
        IotDescriptor descriptor = new IotDescriptor();
        descriptor.setName("Living Room");
        descriptor.setDescription("客厅");
        IotMethod method = new IotMethod();
        method.setDescription("开灯");
        Map<String, IotMethod> methods = new LinkedHashMap<>();
        methods.put("Turn On", method);
        descriptor.setMethods(methods);

        ToolsSessionHolder holder = new ToolsSessionHolder("s1", null, null);
        invokeRegister("registerMethodTools", holder, descriptor);

        assertThat(holder.getFunction("iot_living_room_turn_on")).isNotNull();
        assertThat(holder.getFunction("iot_living_room_turn_on").getToolDefinition().name()).isEqualTo("iot_living_room_turn_on");
    }

    @Test
    void multiParamMethodSchemaKeepsAllParameters() {
        IotDescriptor descriptor = new IotDescriptor();
        descriptor.setName("Light");
        descriptor.setDescription("灯");
        IotMethod method = new IotMethod();
        method.setDescription("设置颜色");

        Map<String, IotMethodParameter> params = new LinkedHashMap<>();
        IotMethodParameter red = new IotMethodParameter();
        red.setType("integer");
        red.setDescription("红色分量");
        params.put("red", red);
        IotMethodParameter green = new IotMethodParameter();
        green.setType("integer");
        green.setDescription("绿色分量");
        params.put("green", green);
        method.setParameters(params);

        Map<String, IotMethod> methods = new LinkedHashMap<>();
        methods.put("SetColor", method);
        descriptor.setMethods(methods);

        ToolsSessionHolder holder = new ToolsSessionHolder("s1", null, null);
        invokeRegister("registerMethodTools", holder, descriptor);

        String schema = holder.getFunction("iot_light_setcolor").getToolDefinition().inputSchema();
        assertThat(schema).contains("\"red\"").contains("\"green\"").contains("response_success");
    }

    /** 注册时捕获会话对象：会话换号后，工具照样发到这条会话上 */
    @Test
    void methodToolsFollowTheSessionAcrossAnIdChange() {
        MessageSender sender = mock(MessageSender.class);
        ReflectionTestUtils.setField(iotService, "messageService", sender);
        ChatSession session = longConnection("old-id");
        IotDescriptor descriptor = new IotDescriptor();
        descriptor.setName("Lamp");
        descriptor.setDescription("台灯");
        IotMethod method = new IotMethod();
        method.setDescription("开灯");
        descriptor.setMethods(new LinkedHashMap<>(Map.of("TurnOn", method)));
        session.getIotDescriptors().put("Lamp", descriptor);
        ToolsSessionHolder holder = new ToolsSessionHolder("old-id", null, null);
        ReflectionTestUtils.invokeMethod(iotService, "registerMethodTools", session, holder, descriptor);

        session.setSessionId("new-id");
        String result = holder.getFunction("iot_lamp_turnon").call("{\"response_success\":\"开了\"}", new ToolContext(Map.of()));

        assertThat(result).contains("开了");
        verify(sender).sendIotCommandMessage(eq(session), anyList());
    }

    /** 会话号可换的长连接 */
    private static ChatSession longConnection(String sessionId) {
        return new ChatSession(sessionId) {
            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public boolean isAudioChannelOpen() {
                return true;
            }

            @Override
            public void close() {
            }

            @Override
            public String deviceStateOnConnect() {
                return DeviceBO.DEVICE_STATE_STANDBY;
            }

            @Override
            public String deviceStateOnClose() {
                return DeviceBO.DEVICE_STATE_STANDBY;
            }

            @Override
            public void sendTextMessage(String message) {
            }

            @Override
            public void sendBinaryMessage(byte[] message, long timestamp) {
            }
        };
    }

    private void invokeRegister(String methodName, ToolsSessionHolder holder, IotDescriptor descriptor) {
        ReflectionTestUtils.invokeMethod(iotService, methodName, mock(ChatSession.class), holder, descriptor);
    }
}
