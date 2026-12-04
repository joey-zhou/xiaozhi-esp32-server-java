package com.xiaozhi.ai.stt.providers;

import com.alibaba.nls.client.protocol.InputFormatEnum;
import com.alibaba.nls.client.protocol.NlsClient;
import com.alibaba.nls.client.protocol.SampleRateEnum;
import com.alibaba.nls.client.protocol.asr.SpeechTranscriber;
import com.alibaba.nls.client.protocol.asr.SpeechTranscriberListener;
import com.alibaba.nls.client.protocol.asr.SpeechTranscriberResponse;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.AppVirtualThreads;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 阿里云 NLS 实时语音识别服务，按 configId 复用 NlsClient 并以引用计数管理退休关闭。
 */
@Slf4j
public class AliyunNlsSttService implements SttService {

    private static final ThreadFactory SEND_THREADS = AppVirtualThreads.factory("nls-stt-send-");
    private static final String PROVIDER_NAME = "aliyun-nls";
    /** 阿里云NLS服务的默认URL */
    private static final String NLS_URL = "wss://nls-gateway.aliyuncs.com/ws/v1";
    private static final long RECOGNITION_TIMEOUT_MS = 90_000;

    /** 全局NlsClient缓存（按configId共享） */
    private static final ConcurrentHashMap<Integer, CachedNlsClient> globalClientCache = new ConcurrentHashMap<>();

    /** 带引用计数的 NlsClient 包装：token 轮换或配置失效时标记退休，待最后使用者释放后关闭 */
    private static class CachedNlsClient {
        final NlsClient client;
        final int tokenHash;
        final AtomicInteger refCount = new AtomicInteger(0);
        volatile boolean retiring;
        private boolean shutdownDone;

        CachedNlsClient(NlsClient client, int tokenHash) {
            this.client = client;
            this.tokenHash = tokenHash;
        }

        synchronized void retireWhenIdle() {
            retiring = true;
            shutdownIfIdle();
        }

        synchronized void release() {
            if (refCount.decrementAndGet() <= 0) {
                shutdownIfIdle();
            }
        }

        private void shutdownIfIdle() {
            if (retiring && refCount.get() <= 0 && !shutdownDone) {
                shutdownDone = true;
                try {
                    client.shutdown();
                } catch (Exception e) {
                    log.warn("关闭旧NlsClient失败", e);
                }
            }
        }
    }

    private final ConfigBO config;
    /** Token管理器 */
    private final ProviderTokenClient tokenClient;

    public AliyunNlsSttService(ConfigBO config, ProviderTokenClient tokenClient) {
        this.config = config;
        this.tokenClient = tokenClient;
    }

    private SpeechTranscriber newTranscriber(NlsClient client, SpeechTranscriberListener listener) throws Exception {
        SpeechTranscriber transcriber = new SpeechTranscriber(client, listener);
        transcriber.setAppKey(config.getApiKey());
        transcriber.setFormat(InputFormatEnum.PCM);
        transcriber.setSampleRate(SampleRateEnum.SAMPLE_RATE_16K);
        transcriber.setEnableIntermediateResult(true);
        transcriber.setEnablePunctuation(true);
        return transcriber;
    }

    private CachedNlsClient acquireClient() throws Exception {
        String currentToken = tokenClient.getToken(config);
        if (currentToken == null) {
            throw new IllegalStateException("无法获取阿里云Token");
        }
        int currentHash = currentToken.hashCode();
        // 在 compute 内原子完成判断与 refCount++，避免与 clearClientCache 的退休标记竞态
        return globalClientCache.compute(config.getConfigId(), (k, existing) -> {
            if (existing != null && existing.tokenHash == currentHash) {
                existing.refCount.incrementAndGet();
                return existing;
            }
            if (existing != null) {
                existing.retireWhenIdle();
            }
            CachedNlsClient created = new CachedNlsClient(new NlsClient(NLS_URL, currentToken), currentHash);
            created.refCount.incrementAndGet();
            return created;
        });
    }

    /** 移出缓存并关闭底层 Netty 客户端 */
    public static void clearClientCache(Integer configId) {
        if (configId == null) {
            return;
        }
        CachedNlsClient removed = globalClientCache.remove(configId);
        if (removed != null) {
            try {
                removed.client.shutdown();
            } catch (Exception e) {
                log.warn("关闭NlsClient失败", e);
            }
        }
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioSink) {
        return stream(audioSink, text -> {
        });
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
        if (audioSink == null) {
            log.error("音频数据流为空");
            return SttResult.textOnly("");
        }

        StringBuilder resultBuilder = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean failed = new AtomicBoolean();
        SpeechTranscriber transcriber = null;
        CachedNlsClient cachedClient = null;

        try {
            cachedClient = acquireClient();
            SpeechTranscriberListener listener = newListener(resultBuilder, onPartialText, failed, latch);
            transcriber = newTranscriber(cachedClient.client, listener);
            transcriber.start();
            startSending(transcriber, audioSink, failed, latch);

            boolean finished = latch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            String result;
            synchronized (resultBuilder) {
                result = resultBuilder.toString().trim();
            }
            if (!finished) {
                log.warn("NLS实时识别超时，已识别: {}", result);
                return SttResult.textOnly(result).withFailureIfEmpty(SttResult.FAILURE_TIMEOUT);
            }
            return failed.get()
                    ? SttResult.textOnly(result).withFailure(SttResult.FAILURE_UPSTREAM_ERROR)
                    : SttResult.textOnly(result);
        } catch (Exception e) {
            log.error("阿里云NLS实时识别失败", e);
            clearClientCache(config.getConfigId());
            return SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
        } finally {
            if (transcriber != null) {
                try {
                    transcriber.close();
                } catch (Exception e) {
                    log.warn("关闭SpeechTranscriber失败", e);
                }
            }
            if (cachedClient != null) {
                cachedClient.release();
            }
        }
    }

    private static SpeechTranscriberListener newListener(StringBuilder resultBuilder, Consumer<String> onPartialText,
                                                         AtomicBoolean failed, CountDownLatch latch) {
        return new SpeechTranscriberListener() {
            @Override
            public void onTranscriberStart(SpeechTranscriberResponse response) {
            }

            @Override
            public void onSentenceBegin(SpeechTranscriberResponse response) {
            }

            @Override
            public void onSentenceEnd(SpeechTranscriberResponse response) {
                String text = response.getTransSentenceText();
                if (text != null && !text.isEmpty()) {
                    synchronized (resultBuilder) {
                        resultBuilder.append(text);
                    }
                }
                notifyPartial(onPartialText, text);
            }

            @Override
            public void onTranscriptionResultChange(SpeechTranscriberResponse response) {
                notifyPartial(onPartialText, response.getTransSentenceText());
            }

            @Override
            public void onTranscriptionComplete(SpeechTranscriberResponse response) {
                latch.countDown();
            }

            @Override
            public void onFail(SpeechTranscriberResponse response) {
                log.warn("NLS实时识别失败 - TaskId: {}, Status: {}, StatusText: {}",
                        response.getTaskId(), response.getStatus(), response.getStatusText());
                failed.set(true);
                latch.countDown();
            }
        };
    }

    private static void startSending(SpeechTranscriber transcriber, Flux<byte[]> audioSink,
                                     AtomicBoolean failed, CountDownLatch latch) {
        SEND_THREADS.newThread(() -> {
            try {
                audioSink.subscribe(
                        chunk -> {
                            if (chunk == null || chunk.length == 0) {
                                return;
                            }
                            try {
                                transcriber.send(chunk);
                            } catch (Exception e) {
                                log.warn("发送音频数据失败", e);
                            }
                        },
                        error -> {
                            log.warn("音频流处理错误", error);
                            failed.set(true);
                            latch.countDown();
                        },
                        () -> {
                            try {
                                transcriber.stop();
                            } catch (Exception e) {
                                log.warn("停止识别失败", e);
                            }
                        });
            } catch (Exception e) {
                log.error("处理音频流时发生错误", e);
                failed.set(true);
                latch.countDown();
            }
        }).start();
    }

    private static void notifyPartial(Consumer<String> onPartialText, String text) {
        if (onPartialText == null || text == null || text.isEmpty()) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常，已忽略", e);
        }
    }
}

