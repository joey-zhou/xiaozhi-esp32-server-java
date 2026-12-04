package com.xiaozhi.architecture;

import com.xiaozhi.communication.controller.VLChatController;
import com.xiaozhi.device.DeviceController;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

/**
 * 架构守卫共用的无状态路径与协议端点帮手。
 */
final class ArchitectureFixtures {

    private record Endpoint(Class<?> controller, String method) {
    }

    /** 设备直接调用的 HTTP 协议端点（无登录态，不走通用审计与归属注解） */
    private static final Set<Endpoint> DEVICE_PROTOCOL_ENDPOINTS = Set.of(
        new Endpoint(DeviceController.class, "ota"),
        new Endpoint(DeviceController.class, "otaActivate"),
        new Endpoint(VLChatController.class, "vlChat")
    );

    private ArchitectureFixtures() {
    }

    /** surefire 工作目录为模块根，仓库根直跑时退回当前目录 */
    static Path moduleRoot(String module) {
        Path sibling = Paths.get("..", module);
        return Files.isDirectory(sibling) ? sibling : Paths.get(module);
    }

    static boolean isDeviceProtocolEndpoint(Method method) {
        return DEVICE_PROTOCOL_ENDPOINTS.contains(new Endpoint(method.getDeclaringClass(), method.getName()));
    }
}
