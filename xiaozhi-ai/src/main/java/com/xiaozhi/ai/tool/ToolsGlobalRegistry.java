package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.common.model.resp.McpToolSummaryResp;
import jakarta.annotation.Resource;
import org.jetbrains.annotations.NotNull;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class ToolsGlobalRegistry implements ToolCallbackResolver {
    protected static final ConcurrentHashMap<String, ToolCallback> allFunction
            = new ConcurrentHashMap<>();

    @Resource
    private ObjectProvider<GlobalFunction> globalFunctions;

    @Resource
    private GlobalToolRedisRegistry globalToolRedisRegistry;

    /** 启动后把本进程注册的全局工具摘要发布到 Redis，供 server 进程查询 */
    @EventListener(ApplicationReadyEvent.class)
    public void publishGlobalToolMetadata() {
        List<GlobalToolRedisRegistry.ToolSummary> summaries = globalFunctions.orderedStream()
                .map(f -> new GlobalToolRedisRegistry.ToolSummary(f.getToolName(), f.getToolDescription()))
                .toList();
        if (summaries.isEmpty()) {
            return;
        }
        globalToolRedisRegistry.publish(summaries);
    }

    @Override
    public ToolCallback resolve(@NotNull String toolName) {
        return allFunction.get(toolName);
    }

    /** 按会话构建当前启用的全局工具，按工具名有序返回 */
    public Map<String, ToolCallback> getAllFunctions(ToolSession toolSession) {
        Map<String, ToolCallback> functions = new TreeMap<>();
        globalFunctions.orderedStream().forEach(fn -> {
            ToolCallback callback = fn.getFunctionCallTool(toolSession);
            if (callback != null) {
                functions.put(callback.getToolDefinition().name(), callback);
            }
        });
        return functions;
    }

    /** 获取所有已注册全局工具的摘要（按工具名有序） */
    public List<McpToolSummaryResp> getGlobalToolSummaries() {
        return globalFunctions.orderedStream()
                .map(f -> new McpToolSummaryResp(f.getToolName(), f.getToolDescription()))
                .sorted(Comparator.comparing(McpToolSummaryResp::getName, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    public interface GlobalFunction {
        ToolCallback getFunctionCallTool(ToolSession toolSession);

        String getToolName();

        String getToolDescription();
    }
}
