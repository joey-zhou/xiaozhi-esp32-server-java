package com.xiaozhi.ai.tool;

import com.xiaozhi.ai.tool.observation.ToolCallingObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;
import org.springframework.ai.tool.resolution.ToolCallbackResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ToolCallConfig {

    @Bean
    public ToolCallingManager toolCallingManager(ObservationRegistry observationRegistry,
                                                 ObjectProvider<ToolCallbackResolver> toolCallbackResolver,
                                                 ObjectProvider<ToolExecutionExceptionProcessor> exceptionProcessor,
                                                 ToolCallActivityRegistry toolCallActivity) {
        ToolCallbackResolver resolver = toolCallbackResolver.getIfAvailable(() -> name -> null);
        ToolExecutionExceptionProcessor processor = exceptionProcessor.getIfAvailable(
                () -> DefaultToolExecutionExceptionProcessor.builder().build());
        return new XiaoZhiToolCallingManager(observationRegistry, resolver, processor, toolCallActivity);
    }

    /**
     * 注册工具调用观察处理器
     * 这个Bean会自动被Spring的ObservationRegistry发现并注册
     */
    @Bean
    public ToolCallingObservationHandler toolCallingObservationHandler() {
        return new ToolCallingObservationHandler();
    }
}
