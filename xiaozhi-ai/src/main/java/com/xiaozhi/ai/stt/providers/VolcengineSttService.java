package com.xiaozhi.ai.stt.providers;

import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.ai.stt.Hotword;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.xiaozhi.utils.JsonUtil;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.ai.utils.HttpUtil;

import okhttp3.*;
import reactor.core.publisher.Flux;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;
import java.io.ByteArrayInputStream;

import lombok.extern.slf4j.Slf4j;
/**
 * 火山引擎大模型流式语音识别服务
 * 基于 WebSocket 二进制协议实现
 * 
 * @see <a href="https://www.volcengine.com/docs/6561/1354869">大模型流式语音识别API</a>
 */
@Slf4j
public class VolcengineSttService implements SttService {
    private static final String PROVIDER_NAME = "volcengine";

    // WebSocket API地址：双向流式模式（优化版本），仅在结果变化时下发数据包，首尾字时延更优
    private static final String WS_API_URL = "wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async";

    // 直传热词的条数上限。官方按 200 token 计，中文热词按两字一词估，取 60 条留足余量
    private static final int MAX_HOTWORDS = 60;

    /**
     * 资源ID：豆包流式语音识别大模型 2.0 小时版。
     * <p>
     * 1.0 资源（volc.bigasr.sauc.*）只接受旧版控制台的 App ID + Access Token 鉴权，
     * 与新版控制台 API Key 不兼容，故不再支持。并发版为 volc.seedasr.sauc.concurrent。
     */
    private static final String RESOURCE_ID = "volc.seedasr.sauc.duration";

    // 识别超时时间（90秒）
    private static final long RECOGNITION_TIMEOUT_MS = 90000;
    // 队列等待超时时间
    private static final int QUEUE_TIMEOUT_MS = 100;
    // 上游未终结音频流时的兜底上限。取值需远大于设备上行抖动（否则弱网会截断用户没说完的话），
    // 又必须早于火山侧 8 秒无包断连（否则被踢掉连已识别文本都拿不回来）
    private static final long IDLE_TIMEOUT_MS = 5000;

    // 协议常量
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

    /** 新版控制台 API Key，v3 统一使用它鉴权，不再需要 appId */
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
        return stream(audioFlux, text -> {});
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioFlux, Consumer<String> onPartialText) {
        return stream(audioFlux, onPartialText, List.of());
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioFlux, Consumer<String> onPartialText, List<Hotword> hotwords) {
        // 检查配置是否已设置
        if (apiKey == null || apiKey.isBlank()) {
            log.error("火山引擎语音识别配置未设置，无法进行识别");
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        String connectId = UUID.randomUUID().toString();
        AtomicReference<SttResult> finalResult = new AtomicReference<>(SttResult.textOnly(""));
        AtomicBoolean isCompleted = new AtomicBoolean(false);
        AtomicBoolean latchReleased = new AtomicBoolean(false);
        CountDownLatch recognitionLatch = new CountDownLatch(1);
        BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
        AtomicReference<WebSocket> webSocketRef = new AtomicReference<>();

        // 订阅音频流
        audioFlux.subscribe(
                data -> audioQueue.offer(data),
                error -> {
                    log.error("音频流处理错误", error);
                    isCompleted.set(true);
                },
                () -> isCompleted.set(true)
        );

        // 构建请求：v3 使用新版控制台的 X-Api-Key 鉴权
        Request request = new Request.Builder()
                .url(WS_API_URL)
                .addHeader("X-Api-Key", apiKey)
                .addHeader("X-Api-Resource-Id", RESOURCE_ID)
                .addHeader("X-Api-Request-Id", UUID.randomUUID().toString())
                .addHeader("X-Api-Connect-Id", connectId)
                .build();

        HttpUtil.client.newWebSocket(request, new WebSocketListener() {
            private final StringBuilder textBuilder = new StringBuilder();

            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocketRef.set(webSocket);

                // 发送 full client request
                try {
                    byte[] fullRequest = buildFullClientRequest(hotwords);
                    webSocket.send(okio.ByteString.of(fullRequest));
                } catch (Exception e) {
                    log.error("发送 full client request 失败", e);
                    webSocket.close(1000, "发送请求失败");
                }

                // 启动虚拟线程发送音频数据
                Thread.startVirtualThread(() -> {
                    try {
                        long idleMs = 0;
                        while (!isCompleted.get() || !audioQueue.isEmpty()) {
                            byte[] audioChunk = audioQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                            if (audioChunk == null || audioChunk.length == 0) {
                                idleMs += QUEUE_TIMEOUT_MS;
                                if (idleMs >= IDLE_TIMEOUT_MS) {
                                    log.warn("音频流长时间无数据，主动结束识别 - ConnectId: {}", connectId);
                                    break;
                                }
                                continue;
                            }
                            idleMs = 0;
                            try {
                                byte[] audioRequest = buildAudioRequest(audioChunk, false);
                                if (!webSocket.send(okio.ByteString.of(audioRequest))) {
                                    break;
                                }
                            } catch (Exception e) {
                                log.error("发送音频数据时发生错误", e);
                                break;
                            }
                        }

                        // 发送最后一包（空音频，标记结束）
                        try {
                            byte[] lastRequest = buildAudioRequest(new byte[0], true);
                            webSocket.send(okio.ByteString.of(lastRequest));
                        } catch (Exception e) {
                            log.error("发送最后一包时发生错误", e);
                        }
                    } catch (Exception e) {
                        log.error("处理音频流时发生错误", e);
                    }
                });
            }

            @Override
            public void onMessage(WebSocket webSocket, okio.ByteString bytes) {
                try {
                    parseServerResponse(bytes.toByteArray(), textBuilder, finalResult, recognitionLatch, latchReleased, connectId,
                            onPartialText);
                } catch (Exception e) {
                    log.error("解析服务器响应失败", e);
                }
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                log.error("火山引擎识别失败", t);
                finalResult.updateAndGet(current -> current.withFailure(SttResult.FAILURE_UPSTREAM_ERROR));
                if (latchReleased.compareAndSet(false, true)) {
                    recognitionLatch.countDown();
                }
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                if (latchReleased.compareAndSet(false, true)) {
                    recognitionLatch.countDown();
                }
            }
        });

        try {
            // 等待识别完成或超时
            boolean recognized = recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!recognized) {
                log.warn("火山引擎识别超时 - ConnectId: {}", connectId);
                finalResult.updateAndGet(current -> current.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT));
            }
        } catch (InterruptedException e) {
            log.error("等待识别结果时被中断", e);
            Thread.currentThread().interrupt();
            finalResult.updateAndGet(current -> current.withFailureIfEmpty(SttResult.FAILURE_LOCAL_ERROR));
        } finally {
            // 确保关闭 WebSocket 连接
            WebSocket ws = webSocketRef.get();
            if (ws != null) {
                ws.close(1000, "识别完成");
            }
        }

        return finalResult.get();
    }

    /**
     * 构建 full client request 消息
     */
    private byte[] buildFullClientRequest(List<Hotword> hotwords) throws Exception {
        // 构建请求JSON
        ObjectNode requestJson = objectMapper.createObjectNode();

        // user 配置
        ObjectNode user = objectMapper.createObjectNode();
        user.put("uid", "xiaozhi-" + UUID.randomUUID().toString().substring(0, 8));
        requestJson.set("user", user);

        // audio 配置
        ObjectNode audio = objectMapper.createObjectNode();
        audio.put("format", "pcm");
        audio.put("codec", "raw");
        audio.put("rate", 16000);
        audio.put("bits", 16);
        audio.put("channel", 1);
        requestJson.set("audio", audio);

        // request 配置
        ObjectNode request = objectMapper.createObjectNode();
        request.put("model_name", "bigmodel");
        request.put("enable_itn", true);
        request.put("enable_punc", true);
        request.put("enable_ddc", false);
        request.put("show_utterances", true);
        request.put("result_type", "full");
        request.put("enable_emotion_detection", true);
        // 2.0 大模型 SSD 能力，官方建议 ASR 2.0 开启
        request.put("ssd_version", "200");
        // 二遍识别：流式快速出字 + VAD 判停后用非流式模型重识别该分句，提升最终结果准确率。
        // 仅双向流式优化版支持，开启后 definite=true 只出现在非流式重识别的结果中。
        request.put("enable_nonstream", true);
        String context = buildHotwordContext(hotwords);
        if (context != null) {
            request.put("context", context);
        }
        requestJson.set("request", request);

        String jsonStr = objectMapper.writeValueAsString(requestJson);
        byte[] jsonBytes = jsonStr.getBytes("UTF-8");

        // Gzip 压缩
        byte[] compressedPayload = gzipCompress(jsonBytes);

        // 构建二进制消息
        return buildBinaryMessage(FULL_CLIENT_REQUEST, NO_SEQUENCE, JSON_SERIALIZATION, GZIP_COMPRESSION, compressedPayload);
    }

    /**
     * 热词直传：{@code request.context} 是一个 JSON 字符串，内容为 {@code {"hotwords":[{"word":"x"}]}}，
     * 不带权重，优先级高于账号里预建的热词词表。上限 200 token，超出由服务端截断，
     * 这里按条数先收一道，避免整串被截在半个词上。
     */
    private String buildHotwordContext(List<Hotword> hotwords) throws Exception {
        List<Hotword> limited = Hotword.limit(hotwords, MAX_HOTWORDS);
        if (limited.isEmpty()) {
            return null;
        }
        ObjectNode context = objectMapper.createObjectNode();
        var words = context.putArray("hotwords");
        limited.forEach(h -> words.addObject().put("word", h.text()));
        return objectMapper.writeValueAsString(context);
    }

    /**
     * 构建 audio only request 消息
     */
    private byte[] buildAudioRequest(byte[] audioData, boolean isLast) throws Exception {
        // Gzip 压缩音频数据
        byte[] compressedPayload = gzipCompress(audioData);

        byte flags = isLast ? LAST_PACKET : NO_SEQUENCE;

        // 构建二进制消息
        return buildBinaryMessage(AUDIO_ONLY_REQUEST, flags, (byte) 0b0000, GZIP_COMPRESSION, compressedPayload);
    }

    /**
     * 构建二进制消息
     */
    private byte[] buildBinaryMessage(byte messageType, byte flags, byte serialization, byte compression, byte[] payload) {
        ByteBuffer buffer = ByteBuffer.allocate(4 + 4 + payload.length);
        buffer.order(ByteOrder.BIG_ENDIAN);

        // Header (4 bytes)
        byte byte0 = (byte) ((PROTOCOL_VERSION << 4) | HEADER_SIZE);
        byte byte1 = (byte) ((messageType << 4) | flags);
        byte byte2 = (byte) ((serialization << 4) | compression);
        byte byte3 = 0x00; // Reserved

        buffer.put(byte0);
        buffer.put(byte1);
        buffer.put(byte2);
        buffer.put(byte3);

        // Payload size (4 bytes, big-endian)
        buffer.putInt(payload.length);

        // Payload
        buffer.put(payload);

        return buffer.array();
    }

    /**
     * 解析服务器响应
     */
    private void parseServerResponse(byte[] data, StringBuilder textBuilder,
            AtomicReference<SttResult> finalResult, CountDownLatch latch, AtomicBoolean latchReleased,
            String connectId, Consumer<String> onPartialText) throws Exception {
        if (data.length < 4) {
            log.warn("响应数据过短");
            return;
        }

        ByteBuffer buffer = ByteBuffer.wrap(data);
        buffer.order(ByteOrder.BIG_ENDIAN);

        // 解析 header (4 bytes)
        buffer.get(); // byte0: protocol version & header size, 跳过
        byte byte1 = buffer.get();
        byte byte2 = buffer.get();
        buffer.get(); // Reserved byte, 跳过

        // 解析各字段 (仅使用需要的字段)
        int messageType = (byte1 >> 4) & 0x0F;
        int flags = byte1 & 0x0F;
        int compression = byte2 & 0x0F;

        // 检查是否有 sequence number（flags 包含 0b0001 或 0b0011）
        boolean hasSequence = (flags & 0b0001) != 0;
        if (hasSequence && buffer.remaining() >= 4) {
            buffer.getInt(); // 读取并跳过 sequence number
        }

        // 检查消息类型
        if (messageType == (SERVER_ERROR_RESPONSE & 0x0F)) {
            // 错误消息
            if (buffer.remaining() >= 8) {
                int errorCode = buffer.getInt();
                int errorMsgSize = buffer.getInt();
                if (buffer.remaining() >= errorMsgSize) {
                    byte[] errorMsgBytes = new byte[errorMsgSize];
                    buffer.get(errorMsgBytes);
                    String errorMsg = new String(errorMsgBytes, "UTF-8");
                    log.error("火山引擎识别错误 - Code: {}, Message: {}", errorCode, errorMsg);
                }
            }
            finalResult.updateAndGet(current -> current.withFailure(SttResult.FAILURE_UPSTREAM_ERROR));
            if (latchReleased.compareAndSet(false, true)) {
                latch.countDown();
            }
            return;
        }

        if (messageType != (FULL_SERVER_RESPONSE & 0x0F)) {
            return;
        }

        // 读取 payload
        if (buffer.remaining() < 4) {
            return;
        }

        int payloadSize = buffer.getInt();
        if (buffer.remaining() < payloadSize) {
            log.warn("Payload 数据不完整");
            return;
        }

        byte[] payload = new byte[payloadSize];
        buffer.get(payload);

        // 解压缩
        byte[] decompressedPayload;
        if (compression == GZIP_COMPRESSION) {
            decompressedPayload = gzipDecompress(payload);
        } else {
            decompressedPayload = payload;
        }

        // 解析 JSON
        String jsonStr = new String(decompressedPayload, "UTF-8");
        JsonNode responseJson = objectMapper.readTree(jsonStr);

        // 提取识别结果
        if (responseJson.has("result")) {
            JsonNode result = responseJson.get("result");
            if (result.has("text")) {
                String text = result.get("text").asText();
                if (text != null && !text.isEmpty()) {
                    synchronized (textBuilder) {
                        textBuilder.setLength(0);
                        textBuilder.append(text);
                    }
                    // 中间结果旁路通知：双向流式模式下每次结果变化都会下发一包，
                    // 这里的 text 即当前已识别文本，用于上层判断用户是否真的开口。
                    notifyPartialText(onPartialText, text);
                    // 从 utterances 中提取情感（取 definite=true 的分句里的情感）
                    String topEmotion = null;
                    Double topEmotionScore = null;
                    String topEmotionDegree = null;
                    Double topEmotionDegreeScore = null;
                    if (result.has("utterances")) {
                        for (JsonNode utterance : result.get("utterances")) {
                            if (utterance.path("definite").asBoolean(false)
                                    && utterance.has("additions")) {
                                JsonNode additions = utterance.get("additions");
                                String emotion = additions.path("emotion").asText(null);
                                if (emotion != null && !emotion.isEmpty()) {
                                    topEmotion = emotion;
                                    topEmotionScore = additions.path("emotion_score").asDouble(0) > 0 ? additions.path("emotion_score").asDouble() : null;
                                    topEmotionDegree = additions.path("emotion_degree").asText(null);
                                    topEmotionDegreeScore = additions.path("emotion_degree_score").asDouble(0) > 0 ? additions.path("emotion_degree_score").asDouble() : null;
                                }
                            }
                        }
                    }
                    SttResult sttResult;
                    if (topEmotion != null) {
                        sttResult = SttResult.withFullEmotion(text, topEmotion, topEmotionScore, topEmotionDegree, topEmotionDegreeScore);
                    } else {
                        // 本包没有携带情感时沿用已识别到的情感，而不是清空。
                        // 开启二遍识别后，情感只随 definite=true 的非流式分句下发，
                        // 其后到达的流式包不含 definite 分句，直接覆盖会丢失情感。
                        SttResult previous = finalResult.get();
                        sttResult = previous != null && previous.hasEmotion()
                                ? SttResult.withFullEmotion(text, previous.emotion(), previous.emotionScore(),
                                        previous.emotionDegree(), previous.emotionDegreeScore())
                                : SttResult.textOnly(text);
                    }
                    finalResult.set(sttResult);
                }
            }
        }

        // 检查是否是最后一包响应（flags 包含 0b0010 或 0b0011）
        boolean isLast = (flags & 0b0010) != 0;
        if (isLast) {
            SttResult current = finalResult.get();
            log.info("语音识别完成(volcengine): {} [情感: {}, 置信度: {}, 强度: {}, 强度置信度: {}]",
                    current.text(), current.emotion(), current.emotionScore(),
                    current.emotionDegree(), current.emotionDegreeScore());
            if (latchReleased.compareAndSet(false, true)) {
                latch.countDown();
            }
        }
    }

    /**
     * 通知中间识别结果。空文本不回调；回调抛异常不影响识别主流程。
     */
    private void notifyPartialText(Consumer<String> onPartialText, String text) {
        if (onPartialText == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常，已忽略", e);
        }
    }

    /**
     * Gzip 压缩
     */
    private byte[] gzipCompress(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bos)) {
            gzip.write(data);
        }
        return bos.toByteArray();
    }

    /**
     * Gzip 解压缩
     */
    private byte[] gzipDecompress(byte[] data) throws Exception {
        ByteArrayInputStream bis = new ByteArrayInputStream(data);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(bis)) {
            byte[] buffer = new byte[1024];
            int len;
            while ((len = gzip.read(buffer)) != -1) {
                bos.write(buffer, 0, len);
            }
        }
        return bos.toByteArray();
    }
}
