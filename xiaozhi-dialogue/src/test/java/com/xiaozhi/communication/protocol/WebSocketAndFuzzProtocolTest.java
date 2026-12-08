package com.xiaozhi.communication.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaozhi.common.Speech;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.bo.VerifyCodeBO;
import com.xiaozhi.communication.auth.DeviceAuthService;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.common.InstanceIdHolder;
import com.xiaozhi.communication.domain.AudioParams;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.domain.iot.IotDescriptor;
import com.xiaozhi.communication.domain.iot.IotState;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.FakeDevice;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.FakeWebSocketTransport;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.RecordingAecService;
import com.xiaozhi.communication.protocol.ProtocolTestHarness.ScriptedVadService;
import com.xiaozhi.communication.server.websocket.BinaryProtocolCodec;
import com.xiaozhi.communication.server.websocket.DeviceAuthHandshakeInterceptor;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.TestReplyTag;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.CloseStatus;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static com.xiaozhi.communication.protocol.ProtocolTestHarness.awaitUntil;
import static com.xiaozhi.communication.protocol.ProtocolTestHarness.stayFalse;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** WebSocket 握手、OTA 凭据闭环、二进制帧版本与 AEC 参考调度、畸形上行与未绑定设备的协议不变量 */
class WebSocketAndFuzzProtocolTest {

    private static final String DEVICE_ID = "94:a9:90:2b:dd:18";
    private static final String OTHER_DEVICE_ID = "94:a9:90:2b:dd:19";
    private static final String VIRTUAL_DEVICE_ID = "user_chat_7";
    private static final long HIGH_BIT_TS = 0x9ABCDEF0L;
    private static final byte REPLY_MARKER = (byte) 0xAB;
    private static final String HELLO_V2_FOREIGN = "{\"type\":\"hello\",\"version\":2,\"transport\":\"websocket\","
            + "\"features\":{\"mcp\":false,\"aec\":false},"
            + "\"audio_params\":{\"format\":\"opus\",\"sample_rate\":24000,\"channels\":2,\"frame_duration\":20}}";
    private static final String HELLO_NO_FEATURES = "{\"type\":\"hello\",\"version\":1,\"transport\":\"websocket\","
            + "\"audio_params\":{\"format\":\"opus\",\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}";

    private ProtocolTestHarness harness;
    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        harness = ProtocolTestHarness.create();
    }

    @AfterEach
    void tearDown() {
        harness.shutdown();
    }

    @Test
    @DisplayName("hello 回显服务端音频参数与会话号，重复 hello 保持播放并更新服务端 AEC")
    void helloEchoesCapabilityAndRepeatedHelloUpdatesServerAec() {
        FakeDevice device = harness.connect(DEVICE_ID);
        device.sendText(HELLO_V2_FOREIGN);

        JsonNode hello = device.transport().awaitJson("hello");
        assertThat(device.transport().jsonSignatures()).containsExactly("hello");
        assertThat(hello.path("session_id").asText()).isEqualTo(device.sessionId());
        assertThat(hello.path("version").asInt()).isEqualTo(BinaryProtocolCodec.VERSION_V2);
        JsonNode ap = hello.path("audio_params");
        assertThat(ap.path("format").asText()).isEqualTo(AudioParams.SERVER_FORMAT);
        assertThat(ap.path("sample_rate").asInt()).isEqualTo(AudioParams.SERVER_SAMPLE_RATE);
        assertThat(device.session().getDeviceAudioParams().mismatchAgainstServer()).isNotNull();

        device.hello(2, false, true);
        awaitUntil("第二条 hello 已回", () -> countSig(device, "hello") == 2);
        ChatSession initial = device.session();
        assertThat(harness.aec().serverAecRequiredFlags()).endsWith(true);

        List<Speech> speeches = IntStream.range(0, 20)
                .mapToObj(i -> Speech.ofOpus(taggedFrame(i))).toList();
        initial.getPlayer().play(Flux.fromIterable(speeches).concatWith(Flux.never()), new TestReplyTag());
        awaitUntil("下行音频已开始", () -> !harness.aec().references().isEmpty());
        int refsBefore = harness.aec().references().size();

        device.sendText(HELLO_NO_FEATURES);
        awaitUntil("第三条 hello 已回", () -> countSig(device, "hello") == 3);
        awaitUntil("拆 AEC 后播放继续", () -> harness.aec().references().size() > refsBefore);
        assertThat(device.session()).isSameAs(initial);
        assertThat(harness.aec().isActive(device.sessionId())).isFalse();
        assertThat(device.transport().jsonSignatures()).doesNotContain("tts:stop");
    }

    @Test
    @DisplayName("设备标识只认 device-id，无 hello 先 listen 放行，异地幽灵会话广播关闭，OTA token 闭环校验")
    void handshakeIdentityGhostCleanupAndOtaTokenWork() throws Exception {
        FakeWebSocketTransport empty = harness.newTransport();
        harness.connect("", empty);
        assertThat(empty.closeStatus().getCode()).isEqualTo(CloseStatus.BAD_DATA.getCode());

        harness.withBoundDevice(DEVICE_ID, 1);
        FakeWebSocketTransport legacyKey = harness.newTransport()
                .withUri("ws://example.com/ws/xiaozhi/v1/?mac_address=" + DEVICE_ID + "&token=t");
        harness.connect(DEVICE_ID, legacyKey);
        assertThat(legacyKey.closeStatus().getCode()).isEqualTo(CloseStatus.BAD_DATA.getCode());

        FakeWebSocketTransport query = harness.newTransport()
                .withUri("ws://example.com/ws/xiaozhi/v1/?device-id=" + DEVICE_ID + "&token=t");
        FakeDevice device = harness.connect(DEVICE_ID, query);
        device.listenStart(ListenMode.AUTO);
        assertThat(device.session().getDeviceState()).isEqualTo(DeviceState.LISTENING);

        harness.withBoundDevice(OTHER_DEVICE_ID, 1);
        when(harness.deviceRegistry().getInstance(OTHER_DEVICE_ID)).thenReturn("other-instance");
        FakeDevice migrated = harness.connect(OTHER_DEVICE_ID);
        verify(harness.redisBroadcast()).closeDeviceSession(OTHER_DEVICE_ID, migrated.sessionId());

        InstanceIdHolder holder = (InstanceIdHolder) ReflectionTestUtils.getField(harness.sessionManager(), "instanceIdHolder");
        when(harness.deviceRegistry().getInstance(DEVICE_ID)).thenReturn(holder.getInstanceId());
        harness.connect(DEVICE_ID);
        verify(harness.redisBroadcast(), never()).closeDeviceSession(eq(DEVICE_ID), anyString());

        DeviceAuthService auth = new DeviceAuthService();
        ReflectionTestUtils.setField(auth, "secret", "ota-ws-secret");
        ReflectionTestUtils.setField(auth, "expireSeconds", 3600L);
        ReflectionTestUtils.setField(auth, "allowedDevicesConfig", "");
        ReflectionTestUtils.invokeMethod(auth, "init");

        DeviceAuthHandshakeInterceptor interceptor = new DeviceAuthHandshakeInterceptor();
        ReflectionTestUtils.setField(interceptor, "deviceAuthService", auth);

        String token = auth.generateDeviceToken(DEVICE_ID);
        MockHttpServletResponse ok = new MockHttpServletResponse();
        assertThat(handshake(interceptor, DEVICE_ID, token, ok)).isTrue();
        assertThat(ok.getStatus()).isEqualTo(HttpStatus.OK.value());

        MockHttpServletResponse stolen = new MockHttpServletResponse();
        assertThat(handshake(interceptor, OTHER_DEVICE_ID, token, stolen)).isFalse();
        assertThat(stolen.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED.value());

        long expiredTs = System.currentTimeMillis() / 1000 - 3660;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("ota-ws-secret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal((DEVICE_ID.toLowerCase(Locale.ROOT) + "|" + expiredTs).getBytes(StandardCharsets.UTF_8)));
        MockHttpServletResponse expired = new MockHttpServletResponse();
        assertThat(handshake(interceptor, DEVICE_ID, sig + "." + expiredTs, expired)).isFalse();
        assertThat(expired.getStatus()).isEqualTo(HttpStatus.UNAUTHORIZED.value());
    }

    @Test
    @DisplayName("二进制帧版本降级与下行参考帧保序、打断先清参考且新轮不残留")
    void binaryFrameVersionsAndDownlinkAecReferenceOrdering() throws InterruptedException {
        FakeDevice v2 = harness.connect(DEVICE_ID).hello(2).listenStart(ListenMode.AUTO);
        byte[] payload = FakeDevice.frame(ScriptedVadService.NO_SPEECH);
        v2.sendAudio(payload, HIGH_BIT_TS);
        assertThat(harness.vad().lastEchoTimestamp()).isEqualTo(HIGH_BIT_TS).isPositive();

        // 下行真帧与静音帧按序喂 AEC，打断清参考且新轮无残帧
        Player player = v2.session().getPlayer();
        byte[][] head = {opusPayload((byte) 0x11, 32), opusPayload((byte) 0x22, 32)};
        byte[][] tail = {opusPayload((byte) 0x44, 32)};
        player.play(Flux.concat(opusFlux(head), Mono.delay(Duration.ofMillis(250)).thenMany(opusFlux(tail))), new TestReplyTag());
        v2.transport().awaitJson("tts:stop");

        List<byte[]> downlink = v2.transport().binaryPayloads(BinaryProtocolCodec.VERSION_V2);
        List<RecordingAecService.Reference> refs = harness.aec().references();
        assertThat(refs).hasSameSizeAs(downlink);
        assertThat(harness.aec().referenceTimestamps())
                .containsExactlyElementsOf(v2.transport().binaryTimestamps(BinaryProtocolCodec.VERSION_V2))
                .isSorted();
        assertThat(downlink.stream().map(WebSocketAndFuzzProtocolTest::hex).toList())
                .contains(hex(OpusProcessor.silenceFrame()));

        byte[][] first = {opusPayload((byte) 0x61, 32), opusPayload((byte) 0x62, 32)};
        int refsBefore = harness.aec().references().size();
        player.play(Flux.concat(opusFlux(first), Mono.<Speech>never()), new TestReplyTag());
        awaitUntil("首轮参考帧已喂入", () -> harness.aec().references().size() >= refsBefore + first.length);

        AtomicInteger clearedAtStop = new AtomicInteger(-1);
        v2.transport().onTextSent(text -> {
            if (text.contains("\"type\":\"tts\"") && text.contains("\"state\":\"stop\"")) {
                clearedAtStop.compareAndSet(-1, harness.aec().clearReferenceCalls().size());
            }
        });
        long abortAt = DateUtils.millis() & 0xFFFFFFFFL;
        v2.abort("wake_word_detected");
        awaitUntil("打断 tts:stop 出站", () -> countSig(v2, "tts:stop") >= 2);
        assertThat(clearedAtStop).hasValue(1);
        for (Thread sender : harness.aec().references().stream().map(RecordingAecService.Reference::sender).distinct().toList()) {
            assertThat(sender.join(Duration.ofSeconds(5))).isTrue();
        }
        int settled = harness.aec().references().size();

        byte[][] second = {opusPayload((byte) 0x71, 32)};
        player.play(opusFlux(second), new TestReplyTag());
        awaitUntil("新一轮播放结束", () -> countSig(v2, "tts:stop") >= 3);
        List<RecordingAecService.Reference> next = harness.aec().references().subList(settled, harness.aec().references().size());
        assertThat(next.getFirst().timestamp()).isGreaterThan(abortAt);
        assertThat(next.stream().map(r -> hex(r.frame())).toList())
                .contains(hex(second[0])).doesNotContain(hex(first[0]));

        // 错帧触发收发降级 v1，v3 零时间戳
        byte[] bare = new byte[10];
        bare[0] = ScriptedVadService.NO_SPEECH;
        v2.sendRawAudio(bare);
        assertThat(v2.protocolVersion()).isEqualTo(BinaryProtocolCodec.VERSION_V1);

        FakeDevice v3 = harness.connect(OTHER_DEVICE_ID).hello(3).listenStart(ListenMode.AUTO);
        v3.sendAudio(payload, HIGH_BIT_TS);
        assertThat(harness.vad().lastEchoTimestamp()).isZero();
        byte[] opus = opusPayload((byte) 0x5A, 40);
        v3.session().getPlayer().play(Flux.just(Speech.ofOpus(opus)), new TestReplyTag());
        awaitUntil("v3 下行帧已发出", () -> !v3.transport().binaryFrames().isEmpty());
        assertThat(BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V3, v3.transport().binaryFrames().getFirst()).timestamp()).isZero();
    }

    @Test
    @DisplayName("畸形上行/未知类型/空二进制与未绑定设备均保持会话健康，网页虚拟设备自动绑定")
    void malformedInputsAndUnboundDeviceFlow() throws IOException {
        FakeDevice device = harness.connect(DEVICE_ID);
        device.sendText("{\"version\":1,\"transport\":\"websocket\"}");
        device.hello();
        assertThat(device.transport().jsonSignatures()).containsExactly("hello");
        device.transport().clearOutbound();

        device.sendText("{\"type\":\"mcp\"}");
        device.sendText("{\"type\":\"whatever\",\"x\":1}");
        device.sendText("{\"type\":\"ping\"}");
        device.sendText("{\"type\":\"listen\"}");
        device.sendText("not json");
        device.sendText("");
        assertThat(device.transport().textMessages()).isEmpty();

        List<IotDescriptor> descs = new CopyOnWriteArrayList<>();
        List<IotState> states = new CopyOnWriteArrayList<>();
        doAnswer(i -> { descs.addAll(i.getArgument(1)); return null; })
                .when(harness.iotService()).handleDeviceDescriptors(any(ChatSession.class), anyList());
        doAnswer(i -> { states.addAll(i.getArgument(1)); return null; })
                .when(harness.iotService()).handleDeviceStates(any(ChatSession.class), anyList());
        device.iot("[{\"name\":\"Speaker\"}]", "[{\"name\":\"Speaker\",\"state\":{\"volume\":50}}]");
        assertThat(descs).hasSize(1);
        assertThat(states).hasSize(1);

        device.listenStart(ListenMode.AUTO);
        device.sendRawAudio(new byte[0]);
        device.speak(ScriptedVadService.SPEECH_START, ScriptedVadService.SPEECH_END);
        awaitUntil("识别完成", () -> harness.stt().completedStreams() == 1);
        assertThat(harness.vad().processedFrames()).noneMatch(f -> f.length == 0);

        harness.withUnboundDevice(OTHER_DEVICE_ID);
        Path pcm = tempDir.resolve("verify.pcm");
        Files.write(pcm, new byte[3840 * 3]);
        VerifyCodeBO code = new VerifyCodeBO();
        code.setDeviceId(OTHER_DEVICE_ID);
        code.setCode("246813");
        code.setAudioPath(pcm.toString());
        doAnswer(i -> code).when(harness.deviceService()).generateCode(anyString(), anyString(), anyString());

        FakeDevice unbound = harness.connect(OTHER_DEVICE_ID).hello();
        unbound.transport().clearOutbound();
        unbound.sendText("{\"type\":\"ping\"}").sendText("{").sendFrames(ScriptedVadService.SPEECH_START);
        verify(harness.deviceService(), never()).generateCode(anyString(), anyString(), anyString());
        unbound.listenStart(ListenMode.AUTO).listenStart(ListenMode.AUTO);
        assertThat(unbound.transport().awaitJson("tts:sentence_start").path("text").asText()).isEqualTo("246813");
        stayFalse("重复生成验证码", Duration.ofMillis(120), () ->
                Mockito.mockingDetails(harness.deviceService()).getInvocations().stream()
                        .filter(inv -> inv.getMethod().getName().equals("generateCode")).count() > 1);
        verify(harness.deviceService(), times(1)).generateCode(OTHER_DEVICE_ID, unbound.sessionId(), "esp32");

        harness.withUnboundDevice(VIRTUAL_DEVICE_ID);
        AtomicBoolean registered = new AtomicBoolean();
        DeviceBO boundWeb = new DeviceBO();
        boundWeb.setDeviceId(VIRTUAL_DEVICE_ID);
        boundWeb.setUserId(7);
        boundWeb.setRoleId(1);
        RoleBO role = new RoleBO();
        role.setRoleId(1);
        role.setUserId(7);
        role.setRoleName("默认角色");
        DeviceBO unboundWeb = new DeviceBO();
        unboundWeb.setDeviceId(VIRTUAL_DEVICE_ID);
        doAnswer(i -> { registered.set(true); return null; }).when(harness.deviceService()).registerWebChat(7, 1);
        doAnswer(i -> registered.get() ? boundWeb : unboundWeb).when(harness.deviceService()).getBO(VIRTUAL_DEVICE_ID);
        doAnswer(i -> role).when(harness.roleService()).getDefaultOrFirstBO(7);

        FakeDevice web = harness.connect(VIRTUAL_DEVICE_ID).hello();
        web.transport().clearOutbound();
        web.listenText("今天天气怎么样");
        assertThat(web.transport().awaitJson("stt").path("text").asText()).isEqualTo("今天天气怎么样");
        assertThat(web.session().getDevice().getRoleId()).isEqualTo(1);
    }

    private static boolean handshake(DeviceAuthHandshakeInterceptor interceptor, String deviceId, String token,
                                     MockHttpServletResponse response) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("device-id", deviceId);
        req.addHeader("Authorization", "Bearer " + token);
        return interceptor.beforeHandshake(new ServletServerHttpRequest(req), new ServletServerHttpResponse(response), null, new HashMap<>());
    }

    private static byte[] taggedFrame(int index) {
        byte[] f = new byte[60];
        f[0] = REPLY_MARKER;
        f[1] = (byte) index;
        return f;
    }

    private static byte[] opusPayload(byte marker, int len) {
        byte[] p = new byte[len];
        for (int i = 0; i < len; i++) p[i] = (byte) (marker + i);
        return p;
    }

    private static Flux<Speech> opusFlux(byte[]... frames) {
        return Flux.fromIterable(Arrays.stream(frames).map(Speech::ofOpus).toList());
    }

    private static long countSig(FakeDevice device, String sig) {
        return device.transport().jsonSignatures().stream().filter(sig::equals).count();
    }

    private static String hex(byte[] data) {
        return HexFormat.of().formatHex(data);
    }
}
