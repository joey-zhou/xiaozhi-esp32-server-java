package com.xiaozhi.ai.stt.providers;

import com.tencent.asrv2.SpeechRecognizer;
import com.tencent.asrv2.SpeechRecognizerListener;
import com.tencent.asrv2.SpeechRecognizerRequest;
import com.tencent.asrv2.SpeechRecognizerResponse;
import com.tencent.core.ws.Credential;
import com.tencent.core.ws.SpeechClient;
import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.utils.HttpUtil;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 腾讯云实时语音识别服务。
 */
@Slf4j
public class TencentSttService implements SttService {

    private static final String PROVIDER_NAME = "tencent";
    private static final String API_URL = "https://asr.tencentcloudapi.com";
    private static final String WS_API_URL = "wss://asr.cloud.tencent.com/asr/v2/";
    private static final int QUEUE_TIMEOUT_MS = 100;
    private static final long IDLE_TIMEOUT_MS = 5_000;
    private static final long RECOGNITION_TIMEOUT_MS = 90_000;
    private static final int MAX_HOTWORDS = 128;

    private static final OkHttpClient client = HttpUtil.client;

    private String secretId;
    private String secretKey;
    private String appId;
    private final SpeechClient speechClient = new SpeechClient(WS_API_URL);
    private final ConcurrentHashMap<String, SpeechRecognizer> activeRecognizers = new ConcurrentHashMap<>();

    static {
        Thread.startVirtualThread(() -> {
            Request request = new Request.Builder().url(API_URL).head().build();
            try (Response ignored = client.newCall(request).execute()) {
                // 预建连接提速后续请求
            } catch (Exception e) {
                log.warn("腾讯云识别预热连接失败", e);
            }
        });
    }

    public TencentSttService(ConfigBO config) {
        if (config != null) {
            this.secretId = config.getApiKey();
            this.secretKey = config.getApiSecret();
            this.appId = config.getAppId();
        }
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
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
        if (secretId == null || secretKey == null || appId == null) {
            log.error("腾讯云语音识别配置未设置，无法进行识别");
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
        AtomicBoolean isCompleted = new AtomicBoolean();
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

        String voiceId = UUID.randomUUID().toString();
        SpeechRecognizer recognizer = null;
        try {
            SpeechRecognizerRequest request = SpeechRecognizerRequest.init();
            request.setEngineModelType("16k_zh");
            request.setVoiceFormat(1);
            request.setVoiceId(voiceId);
            String hotwordList = toHotwordList(hotwords);
            if (hotwordList != null) {
                request.setHotwordList(hotwordList);
            }

            SpeechRecognizerListener listener = newListener(voiceId, onPartialText, finalResult, failureReason, recognitionLatch);
            recognizer = new SpeechRecognizer(speechClient, new Credential(appId, secretId, secretKey), request, listener);
            activeRecognizers.put(voiceId, recognizer);
            recognizer.start();

            SpeechRecognizer active = recognizer;
            AtomicBoolean stopSent = new AtomicBoolean();
            Thread.startVirtualThread(() -> sendAudioLoop(voiceId, active, audioQueue, isCompleted, stopSent));

            if (!recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                log.warn("腾讯云识别超时 - VoiceId: {}", voiceId);
                timedOut = true;
                if (activeRecognizers.remove(voiceId) != null) {
                    try {
                        recognizer.stop();
                    } catch (Exception e) {
                        log.warn("清理超时识别器资源时发生错误 - VoiceId: {}", voiceId, e);
                    }
                }
            }
        } catch (Exception e) {
            log.error("创建语音识别会话时发生错误", e);
            failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
            activeRecognizers.remove(voiceId);
        } finally {
            if (recognizer != null) {
                try {
                    recognizer.close();
                } catch (Exception e) {
                    log.warn("关闭识别器时发生错误 - VoiceId: {}", voiceId, e);
                }
            }
        }

        SttResult result = SttResult.textOnly(finalResult.get()).withFailure(failureReason.get());
        return timedOut ? result.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT) : result;
    }

    private void sendAudioLoop(String voiceId, SpeechRecognizer recognizer, BlockingQueue<byte[]> audioQueue,
                               AtomicBoolean isCompleted, AtomicBoolean stopSent) {
        try {
            long idleMs = 0;
            while (!isCompleted.get() || !audioQueue.isEmpty()) {
                byte[] chunk = audioQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    idleMs += QUEUE_TIMEOUT_MS;
                    if (idleMs >= IDLE_TIMEOUT_MS) {
                        log.warn("音频流长时间无数据，主动结束识别 - VoiceId: {}", voiceId);
                        break;
                    }
                    continue;
                }
                idleMs = 0;
                if (!activeRecognizers.containsKey(voiceId)) {
                    break;
                }
                try {
                    recognizer.write(chunk);
                } catch (Exception e) {
                    log.warn("发送音频数据时发生错误 - VoiceId: {}", voiceId, e);
                    break;
                }
            }
            if (activeRecognizers.containsKey(voiceId) && !stopSent.getAndSet(true)) {
                try {
                    recognizer.stop();
                } catch (Exception e) {
                    log.warn("停止识别器时发生错误 - VoiceId: {}", voiceId, e);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("处理音频流时发生错误 - VoiceId: {}", voiceId, e);
        }
    }

    private SpeechRecognizerListener newListener(String voiceId, Consumer<String> onPartialText,
                                                 AtomicReference<String> finalResult,
                                                 AtomicReference<String> failureReason,
                                                 CountDownLatch recognitionLatch) {
        return new SpeechRecognizerListener() {
            private final StringBuilder textBuilder = new StringBuilder();

            @Override
            public void onRecognitionStart(SpeechRecognizerResponse response) {
            }

            @Override
            public void onSentenceBegin(SpeechRecognizerResponse response) {
            }

            @Override
            public void onRecognitionResultChange(SpeechRecognizerResponse response) {
                String text = extractText(response);
                if (text != null) {
                    replaceText(textBuilder, text);
                    notifyPartial(onPartialText, voiceId, text);
                }
            }

            @Override
            public void onSentenceEnd(SpeechRecognizerResponse response) {
                String text = extractText(response);
                if (text != null) {
                    replaceText(textBuilder, text);
                    finalResult.set(text);
                    notifyPartial(onPartialText, voiceId, text);
                }
            }

            @Override
            public void onRecognitionComplete(SpeechRecognizerResponse response) {
                String text = extractText(response);
                if (text != null) {
                    finalResult.set(text);
                } else {
                    synchronized (textBuilder) {
                        if (!textBuilder.isEmpty()) {
                            finalResult.set(textBuilder.toString());
                        }
                    }
                }
                recognitionLatch.countDown();
                activeRecognizers.remove(voiceId);
            }

            @Override
            public void onFail(SpeechRecognizerResponse response) {
                log.warn("识别失败 - VoiceId: {}, 错误: {}", voiceId,
                        response.getMessage() != null ? response.getMessage() : "未知错误");
                failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
                recognitionLatch.countDown();
                activeRecognizers.remove(voiceId);
            }

            @Override
            public void onMessage(SpeechRecognizerResponse response) {
            }
        };
    }

    private static String extractText(SpeechRecognizerResponse response) {
        if (response.getResult() == null) {
            return null;
        }
        String text = response.getResult().getVoiceTextStr();
        return text == null || text.isEmpty() ? null : text;
    }

    private static void replaceText(StringBuilder builder, String text) {
        synchronized (builder) {
            builder.setLength(0);
            builder.append(text);
        }
    }

    private static void notifyPartial(Consumer<String> onPartialText, String voiceId, String text) {
        if (onPartialText == null) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常 - VoiceId: {}", voiceId, e);
        }
    }

    /** 映射为「词|权重」逗号分隔表，跳过含分隔符的词，最多 128 条；为空返回 null */
    static String toHotwordList(List<Hotword> hotwords) {
        String list = Hotword.limit(hotwords, MAX_HOTWORDS).stream()
                .filter(h -> h.text().indexOf(',') < 0 && h.text().indexOf('|') < 0)
                .map(h -> h.text() + "|" + h.weight())
                .collect(Collectors.joining(","));
        return list.isEmpty() ? null : list;
    }

    public void shutdown() {
        activeRecognizers.forEach((id, recognizer) -> {
            try {
                recognizer.stop();
                recognizer.close();
            } catch (Exception e) {
                log.warn("关闭识别器时发生错误 - VoiceId: {}", id, e);
            }
        });
        activeRecognizers.clear();
        speechClient.shutdown();
    }
}
