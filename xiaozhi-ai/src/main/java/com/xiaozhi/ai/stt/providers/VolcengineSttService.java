package com.xiaozhi.ai.stt.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.utils.HttpUtil;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import reactor.core.publisher.Flux;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 火山引擎大模型流式语音识别服务（v3 二进制 WebSocket 协议）。
 */
@Slf4j
public class VolcengineSttService implements SttService {

    private static final String PROVIDER_NAME = "volcengine";
    private static final String WS_API_URL = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async";
    /** 资源ID：豆包流式语音识别大模型 2.0 小时版 */
    private static final String RESOURCE_ID = "volc.seedasr.sauc.duration";
    private static final int MAX_HOTWORDS = 60;
    private static final long RECOGNITION_TIMEOUT_MS = 90_000;
    private static final int QUEUE_TIMEOUT_MS = 100;
    private static final long IDLE_TIMEOUT_MS = 5_000;

    private static final byte PROTOCOL_VERSION = 0b0001;
    private static final byte HEADER_SIZE = 0b0001;
    private static final byte FULL_CLIENT_REQUEST = 0b0001;
    private static final byte AUDIO_ONLY_REQUEST = 0b0010;
    private static final byte FULL_SERVER_RESPONSE = (byte) 0b1001;
    private static final byte SERVER_ERROR_RESPONSE = (byte) 0b1111;
    private static final byte JSON_SERIALIZATION = 0b0001;
    private static final byte GZIP_COMPRESSION = 0b0001;
    private static final byte NO_SEQUENCE = 0b0000;
    private static final byte LAST_PACKET = 0b0010;

    private final String apiKey;
    private final ObjectMapper objectMapper = JsonUtil.copy();

    public VolcengineSttService(ConfigBO config) {
        this.apiKey = config.getApiKey();
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    @Override
    public SttResult stream(Flux<byte[]> audioFlux) {
        return stream(audioFlux, text -> {
        });
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioFlux, Consumer<String> onPartialText) {
        return stream(audioFlux, onPartialText, List.of());
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioFlux, Consumer<String> onPartialText, List<Hotword> hotwords) {
        if (apiKey == null || apiKey.isBlank()) {
            log.error("火山引擎语音识别配置未设置，无法进行识别");
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        String connectId = UUID.randomUUID().toString();
        AtomicReference<SttResult> finalResult = new AtomicReference<>(SttResult.textOnly(""));
        AtomicBoolean isCompleted = new AtomicBoolean();
        AtomicBoolean latchReleased = new AtomicBoolean();
        CountDownLatch recognitionLatch = new CountDownLatch(1);
        BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
        AtomicReference<WebSocket> webSocketRef = new AtomicReference<>();

        audioFlux.subscribe(
                audioQueue::offer,
                error -> {
                    log.warn("音频流处理错误", error);
                    isCompleted.set(true);
                },
                () -> isCompleted.set(true));

        Request request = new Request.Builder()
                .url(WS_API_URL)
                .addHeader("X-Api-Key", apiKey)
                .addHeader("X-Api-Resource-Id", RESOURCE_ID)
                .addHeader("X-Api-Request-Id", UUID.randomUUID().toString())
                .addHeader("X-Api-Connect-Id", connectId)
                .build();

        HttpUtil.client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocketRef.set(webSocket);
                try {
                    webSocket.send(ByteString.of(buildFullClientRequest(hotwords)));
                } catch (Exception e) {
                    log.warn("发送 full client request 失败", e);
                    webSocket.close(1000, "发送请求失败");
                }
                Thread.startVirtualThread(() -> sendAudioLoop(webSocket, audioQueue, isCompleted, connectId));
            }

            @Override
            public void onMessage(WebSocket webSocket, ByteString bytes) {
                try {
                    parseServerResponse(bytes.toByteArray(), finalResult, recognitionLatch, latchReleased, onPartialText);
                } catch (Exception e) {
                    log.error("解析服务器响应失败", e);
                }
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                log.warn("火山引擎识别失败", t);
                finalResult.updateAndGet(current -> current.withFailure(SttResult.FAILURE_UPSTREAM_ERROR));
                releaseLatch(latchReleased, recognitionLatch);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                releaseLatch(latchReleased, recognitionLatch);
            }
        });

        try {
            if (!recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.warn("火山引擎识别超时 - ConnectId: {}", connectId);
                finalResult.updateAndGet(current -> current.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalResult.updateAndGet(current -> current.withFailureIfEmpty(SttResult.FAILURE_LOCAL_ERROR));
        } finally {
            WebSocket ws = webSocketRef.get();
            if (ws != null) {
                ws.close(1000, "识别完成");
            }
        }

        return finalResult.get();
    }

    private void sendAudioLoop(WebSocket webSocket, BlockingQueue<byte[]> audioQueue, AtomicBoolean isCompleted,
                               String connectId) {
        try {
            long idleMs = 0;
            while (!isCompleted.get() || !audioQueue.isEmpty()) {
                byte[] chunk = audioQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (chunk == null || chunk.length == 0) {
                    idleMs += QUEUE_TIMEOUT_MS;
                    if (idleMs >= IDLE_TIMEOUT_MS) {
                        log.warn("音频流长时间无数据，主动结束识别 - ConnectId: {}", connectId);
                        break;
                    }
                    continue;
                }
                idleMs = 0;
                try {
                    if (!webSocket.send(ByteString.of(buildAudioRequest(chunk, false)))) {
                        break;
                    }
                } catch (Exception e) {
                    log.warn("发送音频数据时发生错误", e);
                    break;
                }
            }
            try {
                webSocket.send(ByteString.of(buildAudioRequest(new byte[0], true)));
            } catch (Exception e) {
                log.warn("发送最后一包时发生错误", e);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("处理音频流时发生错误", e);
        }
    }

    private byte[] buildFullClientRequest(List<Hotword> hotwords) throws Exception {
        ObjectNode root = objectMapper.createObjectNode();
        root.putObject("user").put("uid", "xiaozhi-" + UUID.randomUUID().toString().substring(0, 8));

        ObjectNode audio = root.putObject("audio");
        audio.put("format", "pcm");
        audio.put("codec", "raw");
        audio.put("rate", 16000);
        audio.put("bits", 16);
        audio.put("channel", 1);

        ObjectNode request = root.putObject("request");
        request.put("model_name", "bigmodel");
        request.put("enable_itn", true);
        request.put("enable_punc", true);
        request.put("enable_ddc", false);
        request.put("show_utterances", true);
        request.put("result_type", "full");
        request.put("enable_emotion_detection", true);
        request.put("ssd_version", "200");
        request.put("enable_nonstream", true);
        String context = buildHotwordContext(hotwords);
        if (context != null) {
            request.put("context", context);
        }

        byte[] payload = gzipCompress(objectMapper.writeValueAsString(root).getBytes(StandardCharsets.UTF_8));
        return buildBinaryMessage(FULL_CLIENT_REQUEST, NO_SEQUENCE, JSON_SERIALIZATION, GZIP_COMPRESSION, payload);
    }

    /** 构造 request.context 热词 JSON（不含权重，上限 60 条），无热词返回 null */
    String buildHotwordContext(List<Hotword> hotwords) throws Exception {
        List<Hotword> limited = Hotword.limit(hotwords, MAX_HOTWORDS);
        if (limited.isEmpty()) {
            return null;
        }
        ObjectNode context = objectMapper.createObjectNode();
        var words = context.putArray("hotwords");
        limited.forEach(h -> words.addObject().put("word", h.text()));
        return objectMapper.writeValueAsString(context);
    }

    private byte[] buildAudioRequest(byte[] audioData, boolean isLast) throws Exception {
        byte flags = isLast ? LAST_PACKET : NO_SEQUENCE;
        return buildBinaryMessage(AUDIO_ONLY_REQUEST, flags, (byte) 0b0000, GZIP_COMPRESSION, gzipCompress(audioData));
    }

    private static byte[] buildBinaryMessage(byte messageType, byte flags, byte serialization, byte compression,
                                             byte[] payload) {
        return ByteBuffer.allocate(8 + payload.length)
                .order(ByteOrder.BIG_ENDIAN)
                .put((byte) ((PROTOCOL_VERSION << 4) | HEADER_SIZE))
                .put((byte) ((messageType << 4) | flags))
                .put((byte) ((serialization << 4) | compression))
                .put((byte) 0x00)
                .putInt(payload.length)
                .put(payload)
                .array();
    }

    private void parseServerResponse(byte[] data, AtomicReference<SttResult> finalResult, CountDownLatch latch,
                                     AtomicBoolean latchReleased, Consumer<String> onPartialText) throws Exception {
        if (data.length < 4) {
            log.warn("响应数据过短");
            return;
        }
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN);
        buffer.get();
        byte byte1 = buffer.get();
        byte byte2 = buffer.get();
        buffer.get();

        int messageType = (byte1 >> 4) & 0x0F;
        int flags = byte1 & 0x0F;
        int compression = byte2 & 0x0F;
        if ((flags & 0b0001) != 0 && buffer.remaining() >= 4) {
            buffer.getInt();
        }

        if (messageType == (SERVER_ERROR_RESPONSE & 0x0F)) {
            handleServerError(buffer, finalResult, latch, latchReleased);
            return;
        }
        if (messageType != (FULL_SERVER_RESPONSE & 0x0F) || buffer.remaining() < 4) {
            return;
        }

        int payloadSize = buffer.getInt();
        if (buffer.remaining() < payloadSize) {
            log.warn("Payload 数据不完整");
            return;
        }
        byte[] payload = new byte[payloadSize];
        buffer.get(payload);
        byte[] body = compression == GZIP_COMPRESSION ? gzipDecompress(payload) : payload;
        applyRecognitionJson(objectMapper.readTree(new String(body, StandardCharsets.UTF_8)),
                finalResult, onPartialText);

        if ((flags & 0b0010) != 0) {
            releaseLatch(latchReleased, latch);
        }
    }

    private static void handleServerError(ByteBuffer buffer, AtomicReference<SttResult> finalResult,
                                          CountDownLatch latch, AtomicBoolean latchReleased) {
        if (buffer.remaining() >= 8) {
            int errorCode = buffer.getInt();
            int errorMsgSize = buffer.getInt();
            if (buffer.remaining() >= errorMsgSize) {
                byte[] msgBytes = new byte[errorMsgSize];
                buffer.get(msgBytes);
                log.warn("火山引擎识别错误 - Code: {}, Message: {}", errorCode, new String(msgBytes, StandardCharsets.UTF_8));
            }
        }
        finalResult.updateAndGet(current -> current.withFailure(SttResult.FAILURE_UPSTREAM_ERROR));
        releaseLatch(latchReleased, latch);
    }

    private static void applyRecognitionJson(JsonNode responseJson, AtomicReference<SttResult> finalResult,
                                             Consumer<String> onPartialText) {
        JsonNode result = responseJson.path("result");
        String text = result.path("text").asText(null);
        if (text == null || text.isEmpty()) {
            return;
        }
        notifyPartialText(onPartialText, text);

        String topEmotion = null;
        Double topEmotionScore = null;
        String topEmotionDegree = null;
        Double topEmotionDegreeScore = null;
        for (JsonNode utterance : result.path("utterances")) {
            if (!utterance.path("definite").asBoolean(false)) {
                continue;
            }
            JsonNode additions = utterance.path("additions");
            String emotion = additions.path("emotion").asText(null);
            if (emotion != null && !emotion.isEmpty()) {
                topEmotion = emotion;
                topEmotionScore = positiveDoubleOrNull(additions, "emotion_score");
                topEmotionDegree = additions.path("emotion_degree").asText(null);
                topEmotionDegreeScore = positiveDoubleOrNull(additions, "emotion_degree_score");
            }
        }

        if (topEmotion != null) {
            finalResult.set(SttResult.withFullEmotion(text, topEmotion, topEmotionScore, topEmotionDegree, topEmotionDegreeScore));
            return;
        }
        // 二遍识别后情感只随 definite 分句下发，后续包不含情感时沿用已有情感
        SttResult prev = finalResult.get();
        finalResult.set(prev != null && prev.hasEmotion()
                ? SttResult.withFullEmotion(text, prev.emotion(), prev.emotionScore(), prev.emotionDegree(), prev.emotionDegreeScore())
                : SttResult.textOnly(text));
    }

    private static Double positiveDoubleOrNull(JsonNode node, String field) {
        double value = node.path(field).asDouble(0);
        return value > 0 ? value : null;
    }

    private static void releaseLatch(AtomicBoolean latchReleased, CountDownLatch latch) {
        if (latchReleased.compareAndSet(false, true)) {
            latch.countDown();
        }
    }

    private static void notifyPartialText(Consumer<String> onPartialText, String text) {
        if (onPartialText == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常，已忽略", e);
        }
    }

    private static byte[] gzipCompress(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bos)) {
            gzip.write(data);
        }
        return bos.toByteArray();
    }

    private static byte[] gzipDecompress(byte[] data) throws Exception {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
            return gzip.readAllBytes();
        }
    }
}
