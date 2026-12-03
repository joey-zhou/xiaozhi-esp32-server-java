package com.xiaozhi.device.domain;

import com.xiaozhi.common.model.bo.DeviceBO;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 已被别人绑定的设备不能改绑；同一用户重复绑定幂等，换角色要发角色变更信号 */
class DeviceBindUserTest {

    private static Device boundTo(Integer userId, Integer roleId) {
        return new Device("aa:bb:cc:dd:ee:ff", "小智", userId, roleId, null, null, null, null, null, null, null,
            DeviceBO.DEVICE_STATE_OFFLINE, null, null);
    }

    @Test
    void aDeviceBoundToSomeoneElseCannotBeTaken() {
        Device device = boundTo(1, 10);

        assertThatThrownBy(() -> device.bindUser(2, 20)).hasMessage("设备已被其他用户绑定");
        assertThat(device.getUserId()).isEqualTo(1);
        assertThat(device.getRoleId()).isEqualTo(10);
    }

    @Test
    void theSameUserWithoutARoleChangesNothing() {
        Device device = boundTo(1, 10);

        device.bindUser(1, null);

        assertThat(device.pullSignals()).isEmpty();
    }

    @Test
    void theSameUserPickingAnotherRoleSignalsTheRoleChange() {
        Device device = boundTo(1, 10);

        device.bindUser(1, 20);

        assertThat(device.getRoleId()).isEqualTo(20);
        assertThat(device.pullSignals()).contains(Device.DomainSignal.ROLE_CHANGED);
    }
}
