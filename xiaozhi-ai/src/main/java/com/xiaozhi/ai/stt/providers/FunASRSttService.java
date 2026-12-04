package com.xiaozhi.ai.stt.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.JsonUtil;

import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import lombok.extern.slf4j.Slf4j;
/**
 * FunASR 2pass 实时语音识别服务。
 */
@Slf4j
public class FunASRSttService implements SttService {

    private static final String PROVIDER_NAME = "funasr";
    private static final String SPEAKING_END = "{\"is_speaking\": false}";
    private static final int QUEUE_TIMEOUT_MS = 100;
    private static final long IDLE_TIMEOUT_MS = 5_000;
    private static final long RECOGNITION_TIMEOUT_MS = 90_000;
    private static final long CONNECT_TIMEOUT_MS = 10_000;

    private final String apiUrl;

    public FunASRSttService(ConfigBO config) {
        this.apiUrl = config.getApiUrl();
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    /** 构造开场消息，热词按协议编码为「词→权重」的 JSON 字符串 */
    static String buildSpeakingStart(List<Hotword> hotwords) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("mode", "2pass");
        message.put("wav_name", "voice.wav");
        message.put("is_speaking", true);
        message.put("wav_format", "pcm");
        message.put("chunk_size", List.of(5, 10, 5));
        message.put("itn", true);
        if (hotwords != null && !hotwords.isEmpty()) {
            Map<String, Integer> weights = new LinkedHashMap<>();
            hotwords.forEach(h -> weights.put(h.text(), h.weight()));
            message.put("hotwords", JsonUtil.toJson(weights));
        }
        return JsonUtil.toJson(message);
    }

    /**
     * 中间结果旁路通知：只传非空文本，且回调异常绝不影响识别主流程
     */
    private void notifyPartialText(Consumer<String> onPartialText, String text) {
        if (onPartialText == null || text == null || text.isBlank()) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常，已忽略", e);
        }
    }

    @Override
    public SttResult stream(Flux<byte[]> audioSink) {
        return stream(audioSink, text -> {
        });
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
        return stream(audioSink, onPartialText, List.of());
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText, List<Hotword> hotwords) {
        String speakingStart = buildSpeakingStart(hotwords);
        BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
        AtomicBoolean isCompleted = new AtomicBoolean();
        StringBuilder offlineResult = new StringBuilder();
        AtomicReference<String> finalResult = new AtomicReference<>("");
        AtomicReference<String> failureReason = new AtomicReference<>();
        CountDownLatch recognitionLatch = new CountDownLatch(1);
        boolean timedOut = false;

        audioSink.subscribe(
                audioQueue::offer,
                error -> {
                    log.warn("音频流处理错误", error);
                    isCompleted.set(true);
                },
                () -> isCompleted.set(true));

        WebSocketClient webSocketClient = new WebSocketClient(URI.create(apiUrl)) {
            @Override
            public void onOpen(ServerHandshake handshake) {
                send(speakingStart);
                Thread.startVirtualThread(() -> sendAudioLoop(this, audioQueue, isCompleted));
            }

            @Override
            public void onMessage(String message) {
                try {
                    JsonNode json = JsonUtil.readTree(message);
                    boolean isFinal = json.path("is_final").asBoolean(false);
                    String mode = json.path("mode").asText(null);
                    String text = json.path("text").asText(null);
                    notifyPartialText(onPartialText, text);
                    if (isFinal && "2pass-offline".equals(mode) && text != null && !text.isEmpty()) {
                        offlineResult.append(text);
                    }
                } catch (Exception e) {
                    log.error("解析FunASR响应失败", e);
                }
            }

            @Override
            public void onClose(int code, String reason, boolean remote) {
                log.debug("FunASR 连接关闭，原因：{}", reason);
                finalResult.set(offlineResult.toString());
                recognitionLatch.countDown();
            }

            @Override
            public void onError(Exception ex) {
                log.warn("FunASR 连接出错", ex);
                failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
                finalResult.set(offlineResult.toString());
                recognitionLatch.countDown();
            }
        };

        try {
            if (!webSocketClient.connectBlocking(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.warn("FunASR WebSocket握手超时或失败");
                failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
            } else if (!recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.warn("FunASR识别超时");
                timedOut = true;
            }
        } catch (Exception e) {
            log.error("FunASR识别过程中发生错误", e);
            failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
        } finally {
            webSocketClient.close();
        }

        SttResult result = SttResult.textOnly(finalResult.get()).withFailure(failureReason.get());
        return timedOut ? result.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT) : result;
    }

    private static void sendAudioLoop(WebSocketClient client, BlockingQueue<byte[]> audioQueue,
                                      AtomicBoolean isCompleted) {
        try {
            long idleMs = 0;
            while (!isCompleted.get() || !audioQueue.isEmpty()) {
                byte[] chunk = audioQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    idleMs += QUEUE_TIMEOUT_MS;
                    if (idleMs >= IDLE_TIMEOUT_MS) {
                        log.warn("音频流长时间无数据，主动结束识别");
                        break;
                    }
                    continue;
                }
                idleMs = 0;
                if (!client.isOpen()) {
                    break;
                }
                client.send(chunk);
            }
            if (client.isOpen()) {
                client.send(SPEAKING_END);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("发送音频数据时发生错误", e);
        }
    }
}
