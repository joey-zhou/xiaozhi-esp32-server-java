package com.xiaozhi.common.model.bo;

import com.fasterxml.jackson.annotation.JsonValue;
import lombok.Data;
import lombok.Getter;
import lombok.experimental.Accessors;

import java.time.LocalDateTime;

@Data
@Accessors(chain = true)
public class ConfigBO {

    public static final String STATE_ENABLED = "1";
    public static final String STATE_DISABLED = "0";
    public static final String DEFAULT_YES = "1";
    public static final String DEFAULT_NO = "0";

    /** configType 取值；前端 types/config.ts 的 ConfigType 镜像这里 */
    public static final String TYPE_LLM = "llm";
    public static final String TYPE_STT = "stt";
    public static final String TYPE_TTS = "tts";
    public static final String TYPE_AGENT = "agent";
    public static final String TYPE_OSS = "oss";

    @Getter
    public enum ModelType {
        chat("chat"),
        vision("vision"),
        intent("intent"),
        embedding("embedding");

        @JsonValue
        private final String value;

        ModelType(String value) {
            this.value = value;
        }
    }

    private Integer configId;
    private Integer userId;
    private String configName;
    private String configDesc;
    private String configType;
    private String modelType;
    private String provider;
    private String appId;
    private String apiKey;
    private String apiSecret;
    private String ak;
    private String sk;
    private String apiUrl;
    private String state;
    private String isDefault;
    private Boolean enableThinking;
    /** 模型上下文长度(token)，对话按它做压缩预算 */
    private Integer contextLength;
    /** 模型能直接看图，前端按模型清单带出 */
    private Boolean imageInput;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /** 模型能否直接看图 */
    public boolean acceptsImages() {
        return Boolean.TRUE.equals(imageInput);
    }
}
