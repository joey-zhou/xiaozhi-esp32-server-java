package com.xiaozhi.ai.mcp.server.impl;

import com.xiaozhi.ai.mcp.server.McpToolQueryService;
import com.xiaozhi.common.model.resp.McpToolSummaryResp;
import com.xiaozhi.ai.tool.GlobalToolRedisRegistry;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.util.List;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service
public class McpToolQueryServiceImpl implements McpToolQueryService {

    @Resource
    private ToolsGlobalRegistry toolsGlobalRegistry;

    @Resource
    private GlobalToolRedisRegistry globalToolRedisRegistry;

    @Override
    public List<McpToolSummaryResp> getSystemGlobalToolSummaries() {
        List<McpToolSummaryResp> inMemory = toolsGlobalRegistry.getGlobalToolSummaries();
        if (!inMemory.isEmpty()) {
            return inMemory;
        }
        return globalToolRedisRegistry.getAll().stream()
                .map(t -> new McpToolSummaryResp(t.getName(), t.getDescription()))
                .toList();
    }
}
