package com.xiaozhi.communication.auth;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

/** 设备 token 与视觉 token 签发校验闭环及白名单规范化。 */
class DeviceAuthServiceTest {

    private static final String DEVICE_ID = "aa:bb:cc:dd:ee:ff";

    private static DeviceAuthService service(String secret) {
        return service(secret, "");
    }

    private static DeviceAuthService service(String secret, String allowed) {
        DeviceAuthService service = new DeviceAuthService();
        ReflectionTestUtils.setField(service, "secret", secret);
        ReflectionTestUtils.setField(service, "expireSeconds", 3600L);
        ReflectionTestUtils.setField(service, "allowedDevicesConfig", allowed);
        ReflectionTestUtils.invokeMethod(service, "init");
        return service;
    }

    @Test
    void deviceTokenRoundTripAndRejections() {
        DeviceAuthService svc = service("test-secret");
        assertThat(svc.isEnabled()).isTrue();
        String token = svc.generateDeviceToken(DEVICE_ID);

        assertThat(token).isNotBlank().doesNotContain(" ");
        assertThat(svc.verifyDeviceToken(token, DEVICE_ID)).isTrue();
        assertThat(svc.verifyDeviceToken(token, "AA:BB:CC:DD:EE:FF")).isTrue();
        assertThat(svc.verifyDeviceToken(token, "11:22:33:44:55:66")).isFalse();
        assertThat(svc.verifyDeviceToken("x" + token, DEVICE_ID)).isFalse();
        assertThat(svc.verifyDeviceToken("not-a-token", DEVICE_ID)).isFalse();
        assertThat(svc.verifyDeviceToken("", DEVICE_ID)).isFalse();
        assertThat(service("secret-b").verifyDeviceToken(token, DEVICE_ID)).isFalse();

        ReflectionTestUtils.setField(svc, "expireSeconds", -1L);
        assertThat(svc.verifyDeviceToken(token, DEVICE_ID)).isFalse();

        DeviceAuthService disabled = service("");
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.generateDeviceToken(DEVICE_ID)).isEmpty();
        assertThat(disabled.verifyDeviceToken("any.123", DEVICE_ID)).isFalse();
    }

    @Test
    void allowedDevicesMatchCaseInsensitive() {
        DeviceAuthService svc = service("s", "AA:BB:CC:DD:EE:FF, 11:22:33:44:55:66");

        assertThat(svc.isAllowedDevice(DEVICE_ID)).isTrue();
        assertThat(svc.isAllowedDevice("11:22:33:44:55:66")).isTrue();
        assertThat(svc.isAllowedDevice("99:99:99:99:99:99")).isFalse();
        assertThat(svc.isAllowedDevice(null)).isFalse();
    }

    @Test
    void visionTokenRoundTripAndRejections() {
        DeviceAuthService svc = service("");
        String token = svc.generateVisionToken("session|1", DEVICE_ID);

        assertThat(svc.verifyVisionToken(token)).isEqualTo(new DeviceAuthService.VisionToken("session|1", DEVICE_ID));
        assertThat(svc.verifyVisionToken(svc.generateVisionToken("s", null)).deviceId()).isEmpty();
        assertThat(svc.verifyVisionToken(token + "x")).isNull();
        assertThat(svc.verifyVisionToken("session-1")).isNull();
        assertThat(svc.verifyVisionToken(null)).isNull();
        assertThat(svc.verifyVisionToken("!!!.whatever")).isNull();

        String twoSegments = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("session|device".getBytes(StandardCharsets.UTF_8));
        assertThat(svc.verifyVisionToken(twoSegments + ".sig")).isNull();

        ReflectionTestUtils.setField(svc, "expireSeconds", -10L);
        assertThat(svc.verifyVisionToken(svc.generateVisionToken("session-1", DEVICE_ID))).isNull();
    }
}
