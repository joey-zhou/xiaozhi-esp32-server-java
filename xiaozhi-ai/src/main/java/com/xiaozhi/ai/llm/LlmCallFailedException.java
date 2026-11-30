package com.xiaozhi.ai.llm;

/** 模型调用失败或没有返回内容；message 带服务商原因，网页聊天原样给用户看 */
public class LlmCallFailedException extends RuntimeException {

    public LlmCallFailedException(String message) {
        super(message);
    }

    public LlmCallFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
