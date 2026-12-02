package com.xiaozhi.ai.tts;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 厂商内重试的唯一定义：次数与间隔全部 provider 共用，外层不再套重试。
 */
@Slf4j
public final class TtsRetryPolicy {

    /** 含首次 */
    static final int MAX_ATTEMPTS = 3;
    static final long DELAY_MS = 1000;

    private TtsRetryPolicy() {
    }

    /**
     * 整句合成成文件，失败重来；参数不合法、本地排队被拒、被中断不重试。
     *
     * @return 已写好的音频文件
     * @throws Exception 最后一次的异常
     */
    public static Path synthesizeFile(Callable<Path> once) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                Path path = once.call();
                if (path == null || !Files.exists(path)) {
                    throw new TtsFailedException("没有生成音频文件");
                }
                return path;
            } catch (IllegalArgumentException | TtsOverloadException | InterruptedException e) {
                throw e;
            } catch (Exception e) {
                last = e;
            }
            if (attempt < MAX_ATTEMPTS) {
                log.warn("语音合成第{}次失败，稍后重试", attempt, last);
                Thread.sleep(DELAY_MS);
            }
        }
        throw last;
    }

    /**
     * 合成流只在一帧音频都没产出时才重试。
     * <p>
     * 合成流是逐帧下发音频的，已经 onNext 出去的帧无法撤回。若在中途失败时重新订阅，
     * 整句会从头再合成一遍，用户听到重复片段，重复音频还会被下游写进音频缓存永久留存。
     *
     * @param source 合成流，必须是冷流（重试会重新订阅）
     */
    public static <T> Flux<T> retryIfNothingEmitted(Flux<T> source) {
        return Flux.defer(() -> {
            AtomicBoolean emitted = new AtomicBoolean(false);
            return source
                    .doOnNext(item -> emitted.set(true))
                    .retryWhen(Retry.fixedDelay(MAX_ATTEMPTS - 1, Duration.ofMillis(DELAY_MS))
                            .filter(error -> !emitted.get())
                            .doBeforeRetry(signal -> log.warn("流式语音合成第{}次失败，稍后重试",
                                    signal.totalRetries() + 1, signal.failure())));
        });
    }
}
