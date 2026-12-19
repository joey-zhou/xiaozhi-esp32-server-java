package com.xiaozhi.communication.domain;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public final class HelloMessage extends Message {
    public HelloMessage() {
        super("hello");
    }

    /**
     * 设备声明的二进制帧版本(1/2/3)，缺省按 v1 裸帧
     */
    private Integer version;
    private HelloFeatures features;
    private AudioParams audioParams;

    /** 设备声明了 MCP；features 缺省或字段为 null 都算没声明 */
    public boolean declaresMcp() {
        return features != null && Boolean.TRUE.equals(features.getMcp());
    }

    /** 设备要求服务端做回声消除；缺省同上 */
    public boolean requiresServerAec() {
        return features != null && Boolean.TRUE.equals(features.getAec());
    }
}
