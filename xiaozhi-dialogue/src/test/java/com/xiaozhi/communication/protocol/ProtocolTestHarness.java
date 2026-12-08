package com.xiaozhi.communication.protocol;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.ai.llm.service.AddresseeClassifier;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.tool.ToolsSessionHolder;
import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.DeviceWriter;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.DeviceRegistry;
import com.xiaozhi.communication.common.InstanceIdHolder;
import com.xiaozhi.communication.common.MessageHandler;
import com.xiaozhi.communication.common.RedisBroadcast;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.BinaryProtocolCodec;
import com.xiaozhi.communication.server.websocket.DeviceAuthHandshakeInterceptor;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.communication.server.websocket.WebSocketHandler;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.dialogue.DialogueService;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.event.TtsPlaybackCompletedEvent;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.llm.handler.PersonaCleanup;
import com.xiaozhi.dialogue.llm.tool.device.IotService;
import com.xiaozhi.dialogue.llm.tool.mcp.device.DeviceMcpService;
import com.xiaozhi.dialogue.playback.OpusRecorder;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.playback.ScheduledPlayer;
import com.xiaozhi.dialogue.runtime.BindingNotifier;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.GoodbyeMessageSupplier;
import com.xiaozhi.dialogue.runtime.IntentService;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.SpeechTurn;
import com.xiaozhi.dialogue.runtime.UserSpeechAudio;
import com.xiaozhi.message.service.MessageService;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.AudioUtils;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/** 设备协议测试统一脚手架：装配真实协议与对话组件及可脚本化假体，并提供无 sleep 轮询等待工具 */
class ProtocolTestHarness {

    static final String INSTANCE_ID = "harness-instance";
    static final String GOODBYE_TEXT = "好的，拜拜~有需要随时叫我哦！";
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(2);
    static final ObjectMapper JSON = new ObjectMapper();

    private final SessionManager sessionManager = new SessionManager();
    private final MessageHandler messageHandler = new MessageHandler();
    private final DialogueService dialogueService = new DialogueService();
    private final FaultNotifier faultNotifier = new FaultNotifier();
    private final BindingNotifier bindingNotifier = new BindingNotifier();
    private final WebSocketHandler webSocketHandler = new WebSocketHandler();
    private final IntentService intentService = new IntentService();

    private final AddresseeClassifier addresseeClassifier = new AddresseeClassifier() {
        @Override
        public Verdict judge(ChatModel chatModel, List<Message> history,
                             List<String> spokenSentences, String utterance) {
            return Verdict.DIRECTED;
        }
    };
    private final InstanceIdHolder instanceIdHolder = new InstanceIdHolder(INSTANCE_ID, "8092");
    private final GoodbyeMessageSupplier goodbyeMessages = new GoodbyeMessageSupplier() {
        @Override
        public String get() {
            return GOODBYE_TEXT;
        }
    };
    private final TestEventBus eventBus = new TestEventBus();
    private final MessageSender messageSender = new MessageSender(eventBus.publisher());
    private final PersonaCleanup personaCleanup = new PersonaCleanup();

    private final ScriptedVadService vadService = new ScriptedVadService();
    private final RecordingAecService aecService = new RecordingAecService();
    private final ScriptedSttService sttService = new ScriptedSttService();
    private final RecordingDeviceWriter deviceWriter = new RecordingDeviceWriter();

    private final DeviceService deviceService = mock(DeviceService.class);
    private final RoleService roleService = mock(RoleService.class);
    private final IotService iotService = mock(IotService.class);
    private final TtsServiceFactory ttsServiceFactory = mock(TtsServiceFactory.class);
    private final PersonaFactory personaFactory = mock(PersonaFactory.class);
    private final DeviceMcpService deviceMcpService = mock(DeviceMcpService.class);
    private final StorageServiceFactory storageServiceFactory = mock(StorageServiceFactory.class);
    private final Path dataDir = createDataDir();
    private final RuntimePathConfig runtimePathConfig = new RuntimePathConfig();
    private final MessageService messageService = mock(MessageService.class);
    private final DeviceRegistry deviceRegistry = mock(DeviceRegistry.class);
    private final RedisBroadcast redisBroadcast = mock(RedisBroadcast.class);

    private final Map<String, DeviceBO> deviceProfiles = new ConcurrentHashMap<>();
    private final Map<Integer, RoleBO> roleProfiles = new ConcurrentHashMap<>();
    private final List<FakeDevice> connected = new CopyOnWriteArrayList<>();
    private final AtomicInteger transportSequence = new AtomicInteger();

    static ProtocolTestHarness create() {
        ProtocolTestHarness harness = new ProtocolTestHarness();
        harness.wire();
        return harness;
    }

    private void wire() {
        runtimePathConfig.setDataDir(dataDir.toString());
        inject(sessionManager,
                "applicationContext", eventBus.applicationContext(),
                "deviceService", deviceService,
                "deviceRegistry", deviceRegistry,
                "instanceIdHolder", instanceIdHolder,
                "vadService", vadService,
                "aecService", aecService,
                "personaCleanup", personaCleanup);

        inject(dialogueService,
                "personaFactory", personaFactory,
                "messageService", messageSender,
                "vadService", vadService,
                "aecService", aecService,
                "sessionManager", sessionManager,
                "intentService", intentService,
                "addresseeClassifier", addresseeClassifier,
                "goodbyeMessages", goodbyeMessages,
                "eventPublisher", eventBus.publisher(),
                "storageServiceFactory", storageServiceFactory,
                "runtimePathConfig", runtimePathConfig,
                "faultNotifier", faultNotifier);

        inject(faultNotifier, "ttsFactory", ttsServiceFactory);

        inject(messageHandler,
                "deviceService", deviceService,
                "vadService", vadService,
                "sessionManager", sessionManager,
                "dialogueService", dialogueService,
                "iotService", iotService,
                "roleService", roleService,
                "aecService", aecService,
                "deviceRegistry", deviceRegistry,
                "instanceIdHolder", instanceIdHolder,
                "redisBroadcast", redisBroadcast,
                "bindingNotifier", bindingNotifier,
                "deviceMcpService", deviceMcpService);

        inject(bindingNotifier,
                "deviceService", deviceService,
                "ttsFactory", ttsServiceFactory,
                "storageServiceFactory", storageServiceFactory,
                "runtimePathConfig", runtimePathConfig,
                "personaFactory", personaFactory);

        inject(webSocketHandler,
                "sessionManager", sessionManager,
                "messageHandler", messageHandler);

        for (Object bean : List.of(sessionManager, dialogueService, messageHandler, webSocketHandler,
                faultNotifier, bindingNotifier)) {
            requireAllInjected(bean);
        }

        eventBus.register(sessionManager);
        eventBus.register(dialogueService);
        eventBus.register(vadService);
        stubDefaults();
    }

    private void stubDefaults() {
        lenient().doAnswer(i -> {
            deviceWriter.updateState(i.getArgument(0), i.getArgument(1));
            return null;
        }).when(deviceService).updateState(anyString(), anyString());
        lenient().when(deviceService.batchUpdateState(any(), anyString()))
                .thenAnswer(i -> deviceWriter.batchUpdateState(i.getArgument(0), i.getArgument(1)));
        lenient().when(deviceService.getBO(anyString()))
                .thenAnswer(i -> readDevice(i.getArgument(0)));
        lenient().when(roleService.getBO(any()))
                .thenAnswer(i -> roleProfiles.get(i.<Integer>getArgument(0)));
        lenient().when(personaFactory.buildPersona(any(ChatSession.class)))
                .thenAnswer(i -> buildPersona(i.getArgument(0)));
        lenient().when(personaFactory.buildPersona(any(ChatSession.class), any(), any()))
                .thenAnswer(i -> buildPersona(i.getArgument(0)));
        lenient().when(personaFactory.playerOf(any(ChatSession.class))).thenAnswer(i -> {
            ChatSession s = i.getArgument(0);
            return s.getDialogueContext().ensurePlayer(() -> new ScheduledPlayer(s, messageSender));
        });
        lenient().when(storageServiceFactory.downloadFrom(anyString())).thenAnswer(i -> {
            Path p = runtimePathConfig.resolveStorageKey(i.getArgument(0));
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        });
        roleProfiles.put(defaultRole().getRoleId(), defaultRole());
    }

    /** 照生产的缓存语义：每次读库拿到一份新对象，已写回的工具清单读得到 */
    private DeviceBO readDevice(String deviceId) {
        DeviceBO profile = deviceProfiles.get(deviceId);
        if (profile == null) {
            return null;
        }
        DeviceBO copy = new DeviceBO();
        BeanUtils.copyProperties(profile, copy);
        String mcpList = deviceWriter.mcpListOf(deviceId);
        if (mcpList != null) {
            copy.setMcpList(mcpList);
        }
        return copy;
    }

    private Persona buildPersona(ChatSession session) {
        return session.getDialogueContext().ensurePersona(() -> {
            installToolsSessionHolder(session);
            Player player = session.getDialogueContext().ensurePlayer(() -> {
                Player created = new ScheduledPlayer(session, messageSender);
                created.setOpusRecorder(new OpusRecorder(session, messageService, aecService, storageServiceFactory,
                        runtimePathConfig));
                return created;
            });
            DeviceBO device = session.getDevice();
            RoleBO role = device != null && device.getRoleId() != null
                    ? roleProfiles.get(device.getRoleId()) : defaultRole();
            return Persona.builder()
                    .sessionManager(sessionManager)
                    .sessionId(session.getSessionId())
                    .conversation(Conversation.of(
                            device != null ? device.getDeviceId() : session.getSessionId(),
                            role != null ? role.getRoleId() : defaultRole().getRoleId(),
                            session.getSessionId(),
                            role != null ? role.getRoleDesc() : null,
                            role != null ? role.getUserId() : null))
                    .sttService(sttService)
                    .player(player)
                    .build();
        });
    }

    static void installToolsSessionHolder(ChatSession session) {
        session.getDialogueContext().ensureToolsSessionHolder(
                () -> new ToolsSessionHolder(session.getSessionId(), session.getDevice(), null));
    }

    ProtocolTestHarness withBoundDevice(String deviceId, int roleId) {
        DeviceBO device = new DeviceBO();
        device.setDeviceId(deviceId);
        device.setDeviceName("协议测试设备");
        device.setRoleId(roleId);
        device.setUserId(1);
        device.setType("esp32");
        deviceProfiles.put(deviceId, device);
        roleProfiles.computeIfAbsent(roleId, id -> {
            RoleBO role = new RoleBO();
            role.setRoleId(id);
            role.setUserId(1);
            role.setRoleName("协议测试角色");
            return role;
        });
        return this;
    }

    ProtocolTestHarness withUnboundDevice(String deviceId) {
        DeviceBO device = new DeviceBO();
        device.setDeviceId(deviceId);
        device.setType("esp32");
        deviceProfiles.put(deviceId, device);
        return this;
    }

    ProtocolTestHarness withUnknownDevice(String deviceId) {
        deviceProfiles.remove(deviceId);
        return this;
    }

    FakeDevice connect(String deviceId) {
        if (!deviceProfiles.containsKey(deviceId)) {
            withBoundDevice(deviceId, defaultRole().getRoleId());
        }
        return connect(deviceId, newTransport().withHandshakeHeader("device-id", deviceId));
    }

    FakeDevice connect(String deviceId, FakeWebSocketTransport transport) {
        String id = transport.getHandshakeHeaders().getFirst("device-id");
        if (!StringUtils.hasText(id)) {
            id = queryParam(transport.getUri(), "device-id");
        }
        if (StringUtils.hasText(id)) {
            transport.getAttributes().put(DeviceAuthHandshakeInterceptor.ATTR_DEVICE_ID, id);
        }
        webSocketHandler.afterConnectionEstablished(transport);
        FakeDevice device = new FakeDevice(this, deviceId, transport);
        connected.add(device);
        return device;
    }

    FakeWebSocketTransport newTransport() {
        return new FakeWebSocketTransport("protocol-session-" + transportSequence.incrementAndGet());
    }

    WebSocketHandler webSocketHandler() { return webSocketHandler; }
    MessageHandler messageHandler() { return messageHandler; }
    SessionManager sessionManager() { return sessionManager; }
    DialogueService dialogueService() { return dialogueService; }
    MessageSender messageSender() { return messageSender; }
    IntentService intentService() { return intentService; }
    ChatSession session(String sessionId) { return sessionManager.getSession(sessionId); }
    ScriptedVadService vad() { return vadService; }
    RecordingAecService aec() { return aecService; }
    ScriptedSttService stt() { return sttService; }
    RecordingDeviceWriter deviceWriter() { return deviceWriter; }
    TestEventBus events() { return eventBus; }
    PersonaFactory personaFactory() { return personaFactory; }
    DeviceService deviceService() { return deviceService; }
    RoleService roleService() { return roleService; }
    IotService iotService() { return iotService; }
    TtsServiceFactory ttsServiceFactory() { return ttsServiceFactory; }
    DeviceMcpService deviceMcpService() { return deviceMcpService; }
    DeviceRegistry deviceRegistry() { return deviceRegistry; }
    RedisBroadcast redisBroadcast() { return redisBroadcast; }
    StorageServiceFactory storageServiceFactory() { return storageServiceFactory; }
    RuntimePathConfig runtimePathConfig() { return runtimePathConfig; }

    @SuppressWarnings("unchecked")
    Map<String, String> deviceSessionIndex() {
        return (Map<String, String>) ReflectionTestUtils.getField(sessionManager, "deviceIdToSessionId");
    }

    void shutdown() {
        for (FakeDevice device : connected) {
            ChatSession session = sessionManager.getSession(device.sessionId());
            if (session != null) {
                SpeechTurn speech = session.getDialogueContext().getSpeechTurn();
                UserSpeechAudio audio = speech != null ? speech.audio() : null;
                if (audio != null) {
                    audio.awaitStoredPath(DEFAULT_TIMEOUT);
                }
                if (session.getPlayer() != null) {
                    session.getPlayer().stop();
                }
            }
            device.transport().close();
            webSocketHandler.afterConnectionClosed(device.transport(), CloseStatus.NORMAL);
        }
        connected.clear();
        AudioUtils.deleteDirectory(dataDir);
    }

    // ---- 公共无 sleep 轮询等待 ----

    static void awaitUntil(String description, BooleanSupplier condition) {
        awaitUntil(description, DEFAULT_TIMEOUT, condition);
    }

    static void awaitUntil(String description, Duration timeout, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            LockSupport.parkNanos(POLL_INTERVAL.toNanos());
        }
        if (condition.getAsBoolean()) {
            return;
        }
        throw new AssertionError("等待超时（" + timeout.toMillis() + "ms）：" + description);
    }

    static <T> T awaitPresent(String description, Supplier<T> supplier) {
        return awaitPresent(description, DEFAULT_TIMEOUT, supplier);
    }

    static <T> T awaitPresent(String description, Duration timeout, Supplier<T> supplier) {
        awaitUntil(description, timeout, () -> supplier.get() != null);
        return supplier.get();
    }

    static void stayFalse(String description, Duration duration, BooleanSupplier condition) {
        long deadline = System.nanoTime() + duration.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                throw new AssertionError("不该发生却发生了：" + description);
            }
            LockSupport.parkNanos(POLL_INTERVAL.toNanos());
        }
    }

    static JsonNode readJson(String text) {
        try {
            return JSON.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException("出站消息不是合法 JSON: " + text, e);
        }
    }

    // ---- 内联假体 ----

    static class FakeDevice {
        private final ProtocolTestHarness harness;
        private final String deviceId;
        private final FakeWebSocketTransport transport;

        FakeDevice(ProtocolTestHarness harness, String deviceId, FakeWebSocketTransport transport) {
            this.harness = harness;
            this.deviceId = deviceId;
            this.transport = transport;
        }

        String deviceId() { return deviceId; }
        String sessionId() { return transport.getId(); }
        FakeWebSocketTransport transport() { return transport; }
        ChatSession session() { return harness.sessionManager().getSession(sessionId()); }
        int protocolVersion() {
            return session() instanceof WebSocketChatSession ws
                    ? ws.getProtocolVersion() : BinaryProtocolCodec.VERSION_V1;
        }

        FakeDevice hello() { return hello(1, false, false); }
        FakeDevice hello(Integer version) { return hello(version, false, false); }

        FakeDevice hello(Integer version, boolean mcp, boolean aec) {
            String v = version == null ? "" : "\"version\":" + version + ",";
            return sendText("{\"type\":\"hello\"," + v + "\"transport\":\"websocket\","
                    + "\"features\":{\"mcp\":" + mcp + ",\"aec\":" + aec + "},"
                    + "\"audio_params\":{\"format\":\"opus\",\"sample_rate\":16000,\"channels\":1,\"frame_duration\":60}}");
        }

        FakeDevice listenStart(ListenMode mode) {
            return sendText("{\"type\":\"listen\",\"state\":\"start\",\"mode\":\"" + mode.getValue() + "\"}");
        }

        FakeDevice listenStop() { return sendText("{\"type\":\"listen\",\"state\":\"stop\"}"); }
        FakeDevice listenDetect(String text) { return sendText("{\"type\":\"listen\",\"state\":\"detect\",\"text\":\"" + text + "\"}"); }
        FakeDevice listenText(String text) { return sendText("{\"type\":\"listen\",\"state\":\"text\",\"text\":\"" + text + "\"}"); }
        FakeDevice abort(String reason) { return sendText("{\"type\":\"abort\",\"reason\":\"" + reason + "\"}"); }
        FakeDevice goodbye() { return sendText("{\"type\":\"goodbye\"}"); }

        FakeDevice iot(String descriptorsJson, String statesJson) {
            StringBuilder json = new StringBuilder("{\"type\":\"iot\"");
            if (descriptorsJson != null) json.append(",\"descriptors\":").append(descriptorsJson);
            if (statesJson != null) json.append(",\"states\":").append(statesJson);
            return sendText(json.append("}").toString());
        }

        FakeDevice mcpReply(long id, String resultJson) {
            return sendText("{\"type\":\"mcp\",\"payload\":{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + resultJson + "}}");
        }

        FakeDevice sendText(String rawPayload) { deliver(new TextMessage(rawPayload)); return this; }
        FakeDevice sendAudio(byte[] payload) { return sendAudio(payload, 0L); }
        FakeDevice sendAudio(byte[] payload, long ts) { return sendRawAudio(BinaryProtocolCodec.encode(protocolVersion(), payload, ts)); }
        FakeDevice sendRawAudio(byte[] frame) { deliver(new BinaryMessage(ByteBuffer.wrap(frame))); return this; }

        FakeDevice speak(byte... vadScript) {
            for (byte marker : vadScript) {
                int streamsBefore = harness.stt().streamCalls();
                sendAudio(frame(marker));
                if (marker == ScriptedVadService.SPEECH_START || marker == ScriptedVadService.SPEECH_ROTATE) {
                    awaitUntil("STT 已开始订阅本段音频流", () -> harness.stt().streamCalls() > streamsBefore);
                }
            }
            return this;
        }

        FakeDevice sendFrames(byte... vadScript) {
            for (byte marker : vadScript) {
                sendAudio(frame(marker));
            }
            return this;
        }

        static byte[] frame(byte vadMarker) {
            byte[] payload = new byte[60];
            ThreadLocalRandom.current().nextBytes(payload);
            payload[0] = vadMarker;
            return payload;
        }

        FakeDevice disconnect() { return disconnect(CloseStatus.NORMAL); }

        FakeDevice disconnect(CloseStatus status) {
            transport.close(status);
            harness.webSocketHandler().afterConnectionClosed(transport, status);
            return this;
        }

        private void deliver(WebSocketMessage<?> message) {
            try {
                harness.webSocketHandler().handleMessage(transport, message);
            } catch (Exception e) {
                throw new IllegalStateException("投递上行消息失败", e);
            }
        }
    }

    static class FakeWebSocketTransport implements WebSocketSession {
        record Sent(boolean binary, String text, byte[] payload) {}

        private final String id;
        private final HttpHeaders handshakeHeaders = new HttpHeaders();
        private final Map<String, Object> attributes = new HashMap<>();
        private final List<Sent> outbound = new CopyOnWriteArrayList<>();
        private volatile URI uri = URI.create("ws://example.com/ws/xiaozhi/v1/");
        private volatile boolean open = true;
        private volatile CloseStatus closeStatus;
        private volatile int droppedAfterClose;
        private volatile int textMessageSizeLimit = 65536;
        private volatile int binaryMessageSizeLimit = 65536;
        private volatile Consumer<String> onTextSent;

        FakeWebSocketTransport(String id) { this.id = id; }

        FakeWebSocketTransport withHandshakeHeader(String name, String value) { handshakeHeaders.set(name, value); return this; }
        FakeWebSocketTransport withUri(String uri) { this.uri = URI.create(uri); return this; }
        void breakConnection() { this.open = false; }
        void onTextSent(Consumer<String> hook) { this.onTextSent = hook; }
        List<Sent> outbound() { return List.copyOf(outbound); }
        List<Sent> snapshot() { return new ArrayList<>(outbound); }
        List<String> textMessages() { return outbound.stream().filter(s -> !s.binary()).map(Sent::text).toList(); }
        List<JsonNode> jsonMessages() { return textMessages().stream().map(ProtocolTestHarness::readJson).toList(); }
        List<String> jsonSignatures() { return jsonMessages().stream().map(FakeWebSocketTransport::signature).toList(); }
        Optional<JsonNode> firstJson(String sig) { return jsonMessages().stream().filter(n -> sig.equals(signature(n))).findFirst(); }

        JsonNode awaitJson(String sig) {
            awaitUntil("出站消息 " + sig, () -> firstJson(sig).isPresent());
            return firstJson(sig).orElseThrow();
        }

        List<byte[]> binaryFrames() { return outbound.stream().filter(Sent::binary).map(Sent::payload).toList(); }

        List<byte[]> binaryPayloads(int version) {
            return binaryFrames().stream().map(f -> BinaryProtocolCodec.decode(version, f))
                    .filter(Objects::nonNull).map(BinaryProtocolCodec.Frame::payload).toList();
        }

        List<Long> binaryTimestamps(int version) {
            return binaryFrames().stream().map(f -> BinaryProtocolCodec.decode(version, f))
                    .filter(Objects::nonNull).map(BinaryProtocolCodec.Frame::timestamp).toList();
        }

        CloseStatus closeStatus() { return closeStatus; }
        int droppedAfterClose() { return droppedAfterClose; }
        void clearOutbound() { outbound.clear(); }

        private static String signature(JsonNode node) {
            String type = node.path("type").asText("");
            String state = node.path("state").asText("");
            return state.isEmpty() ? type : type + ":" + state;
        }

        @Override public String getId() { return id; }
        @Override public URI getUri() { return uri; }
        @Override public HttpHeaders getHandshakeHeaders() { return handshakeHeaders; }
        @Override public Map<String, Object> getAttributes() { return attributes; }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 8091); }
        @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 54321); }
        @Override public String getAcceptedProtocol() { return null; }
        @Override public void setTextMessageSizeLimit(int limit) { this.textMessageSizeLimit = limit; }
        @Override public int getTextMessageSizeLimit() { return textMessageSizeLimit; }
        @Override public void setBinaryMessageSizeLimit(int limit) { this.binaryMessageSizeLimit = limit; }
        @Override public int getBinaryMessageSizeLimit() { return binaryMessageSizeLimit; }
        @Override public List<WebSocketExtension> getExtensions() { return List.of(); }
        @Override public boolean isOpen() { return open; }
        @Override public void close() { close(CloseStatus.NORMAL); }

        @Override
        public void close(CloseStatus status) {
            if (closeStatus == null) closeStatus = status;
            open = false;
        }

        @Override
        public void sendMessage(WebSocketMessage<?> message) {
            if (!open) { droppedAfterClose++; return; }
            if (message instanceof TextMessage text) {
                outbound.add(new Sent(false, text.getPayload(), null));
                Consumer<String> hook = onTextSent;
                if (hook != null) hook.accept(text.getPayload());
            } else if (message instanceof BinaryMessage binary) {
                ByteBuffer buf = binary.getPayload();
                byte[] copy = new byte[buf.remaining()];
                buf.duplicate().get(copy);
                outbound.add(new Sent(true, null, copy));
            }
        }
    }

    static class ScriptedVadService extends VadService {
        static final byte NO_SPEECH = 0;
        static final byte SPEECH_START = 1;
        static final byte SPEECH_CONTINUE = 2;
        static final byte SPEECH_END = 3;
        static final byte SPEECH_ROTATE = 4;

        private final Map<String, Boolean> autoSegment = new ConcurrentHashMap<>();
        private final Map<String, Boolean> speaking = new ConcurrentHashMap<>();
        private final Map<String, List<byte[]>> pcm = new ConcurrentHashMap<>();
        private final List<String> modelStateResets = new CopyOnWriteArrayList<>();
        private final List<Long> echoTimestamps = new CopyOnWriteArrayList<>();
        private final List<byte[]> processedFrames = new CopyOnWriteArrayList<>();

        @Override public void initSession(String sessionId) { initSession(sessionId, true); }

        @Override
        public void initSession(String sessionId, boolean autoSegmentEnabled) {
            autoSegment.put(sessionId, autoSegmentEnabled);
            speaking.put(sessionId, false);
            pcm.put(sessionId, new CopyOnWriteArrayList<>());
        }

        @Override public boolean isSessionInitialized(String sessionId) { return autoSegment.containsKey(sessionId); }
        @Override public VadResult processAudio(String sessionId, byte[] opusData) { return processAudio(sessionId, opusData, 0); }

        @Override
        public VadResult processAudio(String sessionId, byte[] opusData, long echoTimestamp) {
            if (!isSessionInitialized(sessionId)) return null;
            processedFrames.add(opusData);
            echoTimestamps.add(echoTimestamp);
            byte marker = opusData.length > 0 ? opusData[0] : NO_SPEECH;
            return switch (marker) {
                case SPEECH_START -> {
                    speaking.put(sessionId, true);
                    pcm.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(opusData);
                    yield new VadResult(VadStatus.SPEECH_START, opusData);
                }
                case SPEECH_CONTINUE -> {
                    pcm.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(opusData);
                    yield new VadResult(VadStatus.SPEECH_CONTINUE, opusData);
                }
                case SPEECH_END -> {
                    speaking.put(sessionId, false);
                    pcm.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(opusData);
                    yield new VadResult(VadStatus.SPEECH_END, opusData);
                }
                case SPEECH_ROTATE -> {
                    List<byte[]> segment = new ArrayList<>(pcm.getOrDefault(sessionId, List.of()));
                    pcm.put(sessionId, new CopyOnWriteArrayList<>(List.of(opusData)));
                    yield new VadResult(VadStatus.SPEECH_ROTATE, opusData, segment);
                }
                default -> new VadResult(VadStatus.NO_SPEECH, null);
            };
        }

        @Override public void onTtsPlaybackEnd(TtsPlaybackCompletedEvent event) { resetVadModelState(event.getSessionId()); }
        @Override public void resetVadModelState(String sessionId) { modelStateResets.add(sessionId); }
        @Override public void resetSession(String sessionId) { autoSegment.remove(sessionId); speaking.remove(sessionId); pcm.remove(sessionId); }

        @Override
        public boolean finishSegment(String sessionId) {
            Boolean current = speaking.get(sessionId);
            if (current == null || !current) return false;
            speaking.put(sessionId, false);
            return true;
        }

        @Override public List<byte[]> getPcmData(String sessionId) { return new ArrayList<>(pcm.getOrDefault(sessionId, List.of())); }
        Boolean autoSegmentOf(String sessionId) { return autoSegment.get(sessionId); }
        List<byte[]> processedFrames() { return List.copyOf(processedFrames); }
        List<Long> echoTimestamps() { return List.copyOf(echoTimestamps); }
        Long lastEchoTimestamp() { return echoTimestamps.isEmpty() ? null : echoTimestamps.getLast(); }
        List<String> modelStateResets() { return List.copyOf(modelStateResets); }
    }

    static class ScriptedSttService implements SttService {
        private static final Duration STREAM_TIMEOUT = Duration.ofSeconds(5);
        private final List<byte[]> receivedFrames = new CopyOnWriteArrayList<>();
        private final AtomicInteger streamCalls = new AtomicInteger();
        private final AtomicInteger completedStreams = new AtomicInteger();
        private volatile List<String> partials = List.of();
        private volatile SttResult finalResult = SttResult.textOnly("");
        private final Deque<SttResult> queuedFinals = new ConcurrentLinkedDeque<>();
        private volatile CountDownLatch releaseGate;

        @Override public String getProviderName() { return "scripted"; }
        @Override public SttResult stream(Flux<byte[]> audioSink) { return stream(audioSink, text -> {}); }

        @Override
        public SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
            streamCalls.incrementAndGet();
            List<String> scriptedPartials = partials;
            AtomicInteger frameIndex = new AtomicInteger();
            try {
                audioSink.doOnNext(frame -> {
                    receivedFrames.add(frame);
                    int idx = frameIndex.getAndIncrement();
                    if (idx < scriptedPartials.size()) {
                        onPartialText.accept(scriptedPartials.get(idx));
                    }
                }).collectList().block(STREAM_TIMEOUT);
            } catch (RuntimeException e) {
                completedStreams.incrementAndGet();
                return SttResult.textOnly("");
            }
            CountDownLatch gate = releaseGate;
            if (gate != null) {
                try { gate.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return SttResult.textOnly(""); }
            }
            completedStreams.incrementAndGet();
            SttResult queued = queuedFinals.poll();
            return queued != null ? queued : finalResult;
        }

        ScriptedSttService withPartials(String... texts) { this.partials = List.of(texts); return this; }
        ScriptedSttService withFinalText(String text) { this.finalResult = SttResult.textOnly(text); return this; }
        ScriptedSttService withFinalTexts(String... texts) {
            queuedFinals.clear();
            for (String text : texts) queuedFinals.add(SttResult.textOnly(text));
            return this;
        }
        ScriptedSttService withFinalResult(SttResult result) { this.finalResult = result; return this; }
        ScriptedSttService hangUntilReleased() { this.releaseGate = new CountDownLatch(1); return this; }
        void release() { CountDownLatch g = releaseGate; if (g != null) g.countDown(); }
        List<byte[]> receivedFrames() { return List.copyOf(receivedFrames); }
        int streamCalls() { return streamCalls.get(); }
        int completedStreams() { return completedStreams.get(); }
        void clearFrames() { receivedFrames.clear(); }
    }

    static class RecordingAecService extends AecService {
        record Reference(String sessionId, byte[] frame, long timestamp, Thread sender) {}

        private final Set<String> initialized = ConcurrentHashMap.newKeySet();
        private final Set<String> serverAecRequired = ConcurrentHashMap.newKeySet();
        private final List<String> initCalls = new CopyOnWriteArrayList<>();
        private final List<String> resetCalls = new CopyOnWriteArrayList<>();
        private final List<String> clearCalls = new CopyOnWriteArrayList<>();
        private final List<Reference> references = new CopyOnWriteArrayList<>();
        private final List<Boolean> requiredFlags = new CopyOnWriteArrayList<>();

        @Override public void initSession(String sessionId) { initCalls.add(sessionId); initialized.add(sessionId); }

        @Override
        public void setServerAecRequired(String sessionId, boolean required) {
            requiredFlags.add(required);
            if (required) { serverAecRequired.add(sessionId); initSession(sessionId); }
            else { serverAecRequired.remove(sessionId); initialized.remove(sessionId); }
        }

        @Override public void resetSession(String sessionId) { resetCalls.add(sessionId); initialized.remove(sessionId); }
        @Override public void feedReference(String sessionId, byte[] opusFrame, byte[] referencePcm, long timestamp) {
            references.add(new Reference(sessionId, opusFrame, timestamp, Thread.currentThread()));
        }
        @Override public byte[] process(String sessionId, byte[] micPcm, long echoTimestamp) { return micPcm; }
        @Override public boolean isActive(String sessionId) { return serverAecRequired.contains(sessionId) && initialized.contains(sessionId); }
        @Override public void clearReference(String sessionId) { clearCalls.add(sessionId); }

        List<String> initCalls() { return List.copyOf(initCalls); }
        List<String> resetCalls() { return List.copyOf(resetCalls); }
        List<String> clearReferenceCalls() { return List.copyOf(clearCalls); }
        List<Boolean> serverAecRequiredFlags() { return List.copyOf(requiredFlags); }
        List<Reference> references() { return List.copyOf(references); }
        List<Long> referenceTimestamps() { return references.stream().map(Reference::timestamp).toList(); }
    }

    static class RecordingDeviceWriter implements DeviceWriter {
        record StateUpdate(String deviceId, String state) {}
        record RoleBinding(String deviceId, Integer roleId) {}
        record McpListUpdate(String deviceId, String mcpList) {}

        private final List<StateUpdate> stateUpdates = new CopyOnWriteArrayList<>();
        private final List<RoleBinding> roleBindings = new CopyOnWriteArrayList<>();
        private final List<McpListUpdate> mcpListUpdates = new CopyOnWriteArrayList<>();

        @Override public void updateState(String deviceId, String state) { stateUpdates.add(new StateUpdate(deviceId, state)); }
        @Override public int batchUpdateState(Set<String> ids, String state) { ids.forEach(id -> updateState(id, state)); return ids.size(); }
        @Override public void updateMcpList(String deviceId, String mcpList) { mcpListUpdates.add(new McpListUpdate(deviceId, mcpList)); }
        @Override public void bindRole(String deviceId, Integer roleId) { roleBindings.add(new RoleBinding(deviceId, roleId)); }
        List<StateUpdate> stateUpdates() { return List.copyOf(stateUpdates); }
        List<RoleBinding> roleBindings() { return List.copyOf(roleBindings); }
        List<McpListUpdate> mcpListUpdates() { return List.copyOf(mcpListUpdates); }

        String mcpListOf(String deviceId) {
            String latest = null;
            for (McpListUpdate update : mcpListUpdates) {
                if (update.deviceId().equals(deviceId)) {
                    latest = update.mcpList();
                }
            }
            return latest;
        }
    }

    static class TestEventBus {
        private final List<Object> beans = new CopyOnWriteArrayList<>();
        private final List<Object> published = new CopyOnWriteArrayList<>();

        void register(Object bean) { beans.add(bean); }

        void publish(Object event) {
            published.add(event);
            for (Object bean : beans) {
                for (Method method : bean.getClass().getMethods()) {
                    EventListener ann = method.getAnnotation(EventListener.class);
                    if (ann != null && matches(ann, method, event)) {
                        invoke(bean, method, event);
                    }
                }
            }
        }

        ApplicationEventPublisher publisher() { return this::publish; }

        ApplicationContext applicationContext() {
            ApplicationContext ctx = mock(ApplicationContext.class);
            doAnswer(i -> { publish(i.getArgument(0)); return null; }).when(ctx).publishEvent(any(Object.class));
            doAnswer(i -> { publish(i.getArgument(0)); return null; }).when(ctx).publishEvent(any(ApplicationEvent.class));
            return ctx;
        }

        List<Object> published() { return List.copyOf(published); }
        <T> List<T> eventsOf(Class<T> type) { return published.stream().filter(type::isInstance).map(type::cast).toList(); }
        void clear() { published.clear(); }

        private static boolean matches(EventListener ann, Method method, Object event) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 1) return params[0].isInstance(event);
            if (params.length > 1) return false;
            for (Class<?> declared : ann.classes()) {
                if (declared.isInstance(event)) return true;
            }
            return false;
        }

        private static void invoke(Object bean, Method method, Object event) {
            try {
                if (method.getParameterCount() == 0) method.invoke(bean);
                else method.invoke(bean, event);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException("事件监听器执行失败: " + method, e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("事件监听器不可访问: " + method, e);
            }
        }
    }

    private static String queryParam(URI uri, String name) {
        String query = uri == null ? null : uri.getRawQuery();
        if (!StringUtils.hasText(query)) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8).equals(name)) {
                return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static Path createDataDir() {
        try { return Files.createTempDirectory("xiaozhi-protocol-"); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static RoleBO defaultRole() {
        RoleBO role = new RoleBO();
        role.setRoleId(1);
        role.setUserId(1);
        role.setRoleName("协议测试角色");
        return role;
    }

    private static void inject(Object target, Object... pairs) {
        for (int i = 0; i < pairs.length; i += 2) {
            ReflectionTestUtils.setField(target, (String) pairs[i], pairs[i + 1]);
        }
    }

    private static void requireAllInjected(Object bean) {
        List<String> missing = new ArrayList<>();
        for (Class<?> t = bean.getClass(); t != null && t != Object.class; t = t.getSuperclass()) {
            for (Field f : t.getDeclaredFields()) {
                if ((f.isAnnotationPresent(Resource.class) || f.isAnnotationPresent(Autowired.class))
                        && ReflectionTestUtils.getField(bean, f.getName()) == null) {
                    missing.add(f.getName());
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(bean.getClass().getSimpleName() + " 缺少注入字段: " + missing);
        }
    }
}
