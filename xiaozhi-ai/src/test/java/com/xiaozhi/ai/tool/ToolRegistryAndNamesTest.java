package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.mcptoolexclude.service.McpToolExcludeService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 工具命名规范、注册编排隔离与工具执行活动计时不变量 */
class ToolRegistryAndNamesTest {

    private static final Duration LIMIT = Duration.ofSeconds(60);

    @Test
    void toolNamesSanitizesIllegalCharsAndTruncatesWithoutCollision() {
        assertThat(ToolNames.of("iot_speaker_mute")).isEqualTo("iot_speaker_mute");
        assertThat(ToolNames.of("iot_living room.light")).isEqualTo("iot_living_room_light");
        assertThat(ToolNames.of("iot_客厅灯")).isEqualTo("iot_客厅灯");

        String a = ToolNames.of("iot_" + "x".repeat(80) + "_power");
        String b = ToolNames.of("iot_" + "x".repeat(80) + "_color");
        assertThat(a).hasSize(64).isNotEqualTo(b).isEqualTo(ToolNames.of("iot_" + "x".repeat(80) + "_power"));
        assertThat(b).hasSize(64);
    }

    @Test
    void registrationServicePassesExclusionsAndIsolatesRegistrarFailures() {
        McpToolExcludeService excludeService = mock(McpToolExcludeService.class);
        ToolRegistrationService service = new ToolRegistrationService();
        ReflectionTestUtils.setField(service, "mcpToolExcludeService", excludeService);

        ToolSession session = mock(ToolSession.class);
        when(session.getRoleId()).thenReturn(7);
        when(session.getToolsSessionHolder()).thenReturn(new ToolsSessionHolder("s1", new DeviceBO(), null));

        Set<String> excluded = Set.of("play_music");
        when(excludeService.getExcludedTools(7)).thenReturn(excluded);
        ToolRegistrar broken = mock(ToolRegistrar.class);
        ToolRegistrar healthy = mock(ToolRegistrar.class);
        doThrow(new IllegalStateException("MCP server 连不上")).when(broken).register(any(), any());
        ReflectionTestUtils.setField(service, "registrars", List.of(broken, healthy));

        service.register(session);

        verify(broken).register(session, excluded);
        verify(healthy).register(session, excluded);
    }

    @Test
    void activityRegistryTracksOverlappingToolsAndSeparatesOwners() {
        ToolCallActivityRegistry registry = new ToolCallActivityRegistry();
        assertThat(registry.remainingQuiet("device#1", LIMIT)).isZero();
        assertThat(registry.remainingQuiet(null, LIMIT)).isZero();

        registry.begin("device#1");
        registry.begin("device#1");
        registry.end("device#1");
        assertThat(registry.remainingQuiet("device#1", LIMIT)).isEqualTo(LIMIT);
        registry.end("device#1");
        assertThat(registry.remainingQuiet("device#1", LIMIT)).isPositive().isLessThanOrEqualTo(LIMIT);

        registry.begin(ToolCallActivityRegistry.key("device-a", 1L));
        assertThat(registry.remainingQuiet(ToolCallActivityRegistry.key("device-b", 1L), LIMIT)).isZero();

        Map<String, Object> ctx = Map.of(ToolSession.CONTEXT_OWNER_ID, "device-a", ToolSession.CONTEXT_TURN_ID, 7L);
        assertThat(ToolCallActivityRegistry.keyOf(ctx)).isEqualTo(ToolCallActivityRegistry.key("device-a", 7L));
        assertThat(ToolCallActivityRegistry.keyOf(Map.of(ToolSession.CONTEXT_TURN_ID, 7L))).isNull();
    }
}
