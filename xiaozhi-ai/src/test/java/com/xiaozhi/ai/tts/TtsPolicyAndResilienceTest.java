package com.xiaozhi.ai.tts;

import com.xiaozhi.ai.tts.providers.SherpaOnnxTtsService;
import com.xiaozhi.ai.tts.providers.VolcengineTtsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** TTS 重试策略、本地合成并发准入与火山 v3 语速/音高换算不变量 */
class TtsPolicyAndResilienceTest {

    @TempDir
    Path tempDir;

    private ThreadPoolExecutor pool;
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void tearDown() {
        release.countDown();
        if (pool != null) {
            pool.shutdownNow();
        }
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "synthExecutor", null);
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "waitTimeoutMs", 8000L);
    }

    @Test
    void synthesizeFileRetriesTransientErrorsAndSkipsBadInputOrOverload() throws Exception {
        Path audio = Files.writeString(tempDir.resolve("a.wav"), "x");
        AtomicInteger attempts = new AtomicInteger();
        assertThat(TtsRetryPolicy.synthesizeFile(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new TtsFailedException("上游 503");
            }
            return audio;
        })).isEqualTo(audio);
        assertThat(attempts).hasValue(2);

        attempts.set(0);
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            return tempDir.resolve("missing.wav");
        })).isInstanceOf(TtsFailedException.class);
        assertThat(attempts).hasValue(TtsRetryPolicy.MAX_ATTEMPTS);

        attempts.set(0);
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException("空");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            throw new TtsOverloadException("排队已满");
        })).isInstanceOf(TtsOverloadException.class);
        assertThat(attempts).hasValue(2);
    }

    @Test
    void sherpaAdmissionEnforcesQueueLimitTimeoutAndCancellation() throws Exception {
        installPool(1, 4);
        assertThat(submitWithAdmission(() -> "音频")).isEqualTo("音频");
        assertThatThrownBy(() -> submitWithAdmission(() -> {
            throw new IllegalStateException("模型未加载");
        })).isInstanceOf(IllegalStateException.class).hasMessage("模型未加载");

        long droppedBefore = droppedCount();
        occupyWorker();
        AtomicBoolean timedOutTaskRan = new AtomicBoolean();
        assertThatThrownBy(() -> submitWithAdmission(() -> {
            timedOutTaskRan.set(true);
            return "音频";
        })).isInstanceOf(TtsOverloadException.class).hasMessageContaining("排队超过");
        assertThat(droppedCount()).isEqualTo(droppedBefore + 1);

        release.countDown();
        CountDownLatch probe = new CountDownLatch(1);
        pool.execute(probe::countDown);
        assertThat(probe.await(3, TimeUnit.SECONDS)).isTrue();
        assertThat(timedOutTaskRan).isFalse();

        pool.shutdownNow();
        CountDownLatch holdFull = new CountDownLatch(1);
        pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(64),
                (RejectedExecutionHandler) ReflectionTestUtils.getField(SherpaOnnxTtsService.class, "REJECTION_HANDLER"));
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "synthExecutor", pool);
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "waitTimeoutMs", 150L);
        CountDownLatch started = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            awaitLatch(holdFull);
        });
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 8; i++) {
            pool.execute(() -> awaitLatch(holdFull));
        }
        try {
            assertThatThrownBy(() -> submitWithAdmission(() -> "音频"))
                    .isInstanceOf(TtsOverloadException.class).hasMessageContaining("排队已满");
        } finally {
            holdFull.countDown();
        }
    }

    @Test
    void volcengineRateAndPitchAnchorsAndClampingWork() throws Exception {
        assertThat(toV3Rate(1.0)).isEqualTo(0);
        assertThat(toV3Rate(2.0)).isEqualTo(100);
        assertThat(toV3Rate(0.5)).isEqualTo(-50);
        assertThat(toV3Rate(1.5)).isEqualTo(50);
        assertThat(toV3Rate(5.0)).isEqualTo(100);
        assertThat(toV3Rate(0.1)).isEqualTo(-50);
        assertThat(toV3Rate(null)).isEqualTo(0);

        assertThat(toV3Pitch(1.0)).isEqualTo(0);
        assertThat(toV3Pitch(2.0)).isEqualTo(12);
        assertThat(toV3Pitch(0.5)).isEqualTo(-12);
        assertThat(toV3Pitch(8.0)).isEqualTo(12);
        assertThat(toV3Pitch(0.05)).isEqualTo(-12);
        assertThat(toV3Pitch(null)).isEqualTo(0);
        assertThat(toV3Pitch(0.0)).isEqualTo(0);
        assertThat(toV3Pitch(-1.0)).isEqualTo(0);
    }

    @SuppressWarnings("unchecked")
    private static <T> T submitWithAdmission(Callable<T> task) throws Exception {
        var m = SherpaOnnxTtsService.class.getDeclaredMethod("submitWithAdmission", Callable.class);
        m.setAccessible(true);
        try {
            return (T) m.invoke(null, task);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (e.getCause() instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    private static int toV3Rate(Double value) throws Exception {
        var m = VolcengineTtsService.class.getDeclaredMethod("toV3Rate", Double.class);
        m.setAccessible(true);
        return (int) m.invoke(null, value);
    }

    private static int toV3Pitch(Double value) throws Exception {
        var m = VolcengineTtsService.class.getDeclaredMethod("toV3Pitch", Double.class);
        m.setAccessible(true);
        return (int) m.invoke(null, value);
    }

    private void installPool(int threads, int queueCapacity) {
        pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                (RejectedExecutionHandler) ReflectionTestUtils.getField(SherpaOnnxTtsService.class, "REJECTION_HANDLER"));
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "synthExecutor", pool);
        ReflectionTestUtils.setField(SherpaOnnxTtsService.class, "waitTimeoutMs", 150L);
    }

    private void occupyWorker() throws InterruptedException {
        CountDownLatch started = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            awaitLatch(release);
        });
        assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long droppedCount() {
        return ((AtomicLong) ReflectionTestUtils.getField(SherpaOnnxTtsService.class, "droppedCount")).get();
    }
}
