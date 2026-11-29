package com.xiaozhi.ai.tts;

/** 合成失败、没有产出音频；message 给日志看，不直接给用户 */
public class TtsFailedException extends RuntimeException {

    public TtsFailedException(String message) {
        super(message);
    }

    public TtsFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
