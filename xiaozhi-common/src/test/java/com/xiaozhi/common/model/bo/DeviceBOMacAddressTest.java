package com.xiaozhi.common.model.bo;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 设备 ID 必须是单播 MAC：冒号或横线分隔，首字节最低位为 0 */
class DeviceBOMacAddressTest {

    @Test
    void unicastMacsInEitherSeparatorAreAccepted() {
        assertThat(DeviceBO.isMacAddress("94:a9:90:2b:dd:18")).isTrue();
        assertThat(DeviceBO.isMacAddress("94-A9-90-2B-DD-18")).isTrue();
    }

    @Test
    void multicastMalformedAndNullAreRejected() {
        assertThat(DeviceBO.isMacAddress("01:00:5e:00:00:01")).isFalse();
        assertThat(DeviceBO.isMacAddress("not-a-mac")).isFalse();
        assertThat(DeviceBO.isMacAddress(null)).isFalse();
    }
}
