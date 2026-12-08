package com.xiaozhi.dialogue.llm.tool.mcp.device;

import com.xiaozhi.communication.domain.DeviceMcpMessage;
import lombok.Getter;
import lombok.Setter;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 设备端mcp相关属性
 */
public class DeviceMcpHolder {
    /**
     * mcp请求ID
     */
    private final AtomicLong mcpRequestId = new AtomicLong(10000L);
    /**
     * mcp初始化完成
     */
    @Getter
    @Setter
    private volatile boolean mcpInitialized = false;
    /**
     * mcp指令阻塞请求表
     */
    @Getter
    private final Map<Long, CompletableFuture<DeviceMcpMessage>> mcpPendingRequests = new ConcurrentHashMap<>();
    /**
     * mcp工具获取游标 用于分页，首次请求为空字符串
     */
    @Getter
    @Setter
    private volatile String mcpCursor = "";

    public Long nextMcpRequestId() {
        return mcpRequestId.getAndIncrement();
    }
}
