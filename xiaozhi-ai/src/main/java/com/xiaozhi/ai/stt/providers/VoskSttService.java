package com.xiaozhi.ai.stt.providers;

import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.monitoring.CountingRejectionHandler;
import com.xiaozhi.utils.AudioUtils;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.vosk.LibVosk;
import org.vosk.LogLevel;
import org.vosk.Model;
import org.vosk.Recognizer;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 基于 Vosk 的本地流式语音识别服务。
 */
@Slf4j
public class VoskSttService implements SttService {

    private static final String PROVIDER_NAME = "vosk";
    private static final int QUEUE_TIMEOUT_MS = 100;
    private static final long IDLE_TIMEOUT_MS = 5_000;
    private static final long RECOGNITION_TIMEOUT_SECONDS = 90;

    // 平台线程池：Recognizer 绑定 JNI native 内存，不能在虚拟线程上跑；SynchronousQueue 不排队，满额即拒绝
    private static final int CORE_RECOGNIZER_THREADS = Runtime.getRuntime().availableProcessors();
    private static final CountingRejectionHandler REJECTION_HANDLER =
            new CountingRejectionHandler(new ThreadPoolExecutor.AbortPolicy());
    private static final ExecutorService recognizerExecutor = new ThreadPoolExecutor(
            CORE_RECOGNIZER_THREADS, CORE_RECOGNIZER_THREADS * 4,
            60L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(r, "vosk-stt-worker");
                t.setDaemon(true);
                return t;
            },
            REJECTION_HANDLER);

    private Model model;
    private String voskModelPath;
    private boolean modelLoaded;
    private final String nativeLibDir;

    public VoskSttService(String nativeLibDir, String voskModelDir) {
        this.nativeLibDir = nativeLibDir;
        this.voskModelPath = voskModelDir;
    }

    public void initialize() throws Exception {
        try {
            String osName = System.getProperty("os.name").toLowerCase();
            String osArch = System.getProperty("os.arch").toLowerCase();
            if (osName.contains("mac") && osArch.contains("aarch64")) {
                Path libPath = Path.of(nativeLibDir).toAbsolutePath().normalize().resolve("libvosk.dylib");
                System.load(libPath.toString());
            }
            LibVosk.setLogLevel(LogLevel.WARNINGS);
            voskModelPath = Path.of(voskModelPath).toAbsolutePath().normalize().toString();
            if (!Files.isDirectory(Path.of(voskModelPath))) {
                throw new Exception("Vosk model directory not found: " + voskModelPath);
            }
            model = new Model(voskModelPath);
            modelLoaded = true;
            log.info("Vosk 模型加载成功！路径: {}", voskModelPath);
        } catch (Exception e) {
            modelLoaded = false;
            throw new Exception("Vosk model loading failed: " + e.getMessage(), e);
        }
    }

    public boolean isModelLoaded() {
        return modelLoaded && model != null;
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
        if (!isModelLoaded()) {
            log.error("Vosk模型未加载，无法进行流式识别！");
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        BlockingQueue<byte[]> audioQueue = new LinkedBlockingQueue<>();
        AtomicBoolean isCompleted = new AtomicBoolean();
        StringBuilder finalResult = new StringBuilder();
        AtomicReference<String> failureReason = new AtomicReference<>();

        Disposable audioSubscription = audioSink.subscribe(
                audioQueue::offer,
                error -> {
                    log.warn("音频流处理错误", error);
                    isCompleted.set(true);
                },
                () -> isCompleted.set(true));

        Future<?> future;
        try {
            future = recognizerExecutor.submit(() -> recognizeLoop(audioQueue, isCompleted, onPartialText, finalResult, failureReason));
        } catch (RejectedExecutionException e) {
            log.warn("Vosk识别线程池已满，拒绝本次识别任务", e);
            audioSubscription.dispose();
            audioQueue.clear();
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        try {
            future.get(RECOGNITION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
        } catch (TimeoutException e) {
            log.warn("Vosk识别超过90秒未完成");
            failureReason.set(SttResult.FAILURE_TIMEOUT);
            future.cancel(true);
        } catch (Exception e) {
            log.error("Vosk识别任务执行失败", e);
            failureReason.set(SttResult.FAILURE_LOCAL_ERROR);
            future.cancel(true);
        } finally {
            audioSubscription.dispose();
        }

        return SttResult.textOnly(finalResult.toString()).withFailure(failureReason.get());
    }

    private void recognizeLoop(BlockingQueue<byte[]> audioQueue, AtomicBoolean isCompleted,
                               Consumer<String> onPartialText, StringBuilder finalResult,
                               AtomicReference<String> failureReason) {
        try (Recognizer recognizer = new Recognizer(model, AudioUtils.SAMPLE_RATE)) {
            String lastPartial = "";
            long idleMs = 0;
            while (!isCompleted.get() || !audioQueue.isEmpty()) {
                byte[] chunk = audioQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (chunk != null) {
                    idleMs = 0;
                    if (recognizer.acceptWaveForm(chunk, chunk.length)) {
                        String text = readField(recognizer.getResult(), "text");
                        if (!text.isEmpty()) {
                            finalResult.append(text);
                            notifyPartial(onPartialText, text);
                        }
                    } else {
                        try {
                            String partial = readField(recognizer.getPartialResult(), "partial");
                            if (!partial.isEmpty() && !partial.equals(lastPartial)) {
                                lastPartial = partial;
                                notifyPartial(onPartialText, partial);
                            }
                        } catch (Exception e) {
                            log.debug("Vosk中间结果解析失败，已忽略", e);
                        }
                    }
                } else {
                    idleMs += QUEUE_TIMEOUT_MS;
                }

                if ((isCompleted.get() && audioQueue.isEmpty()) || idleMs >= IDLE_TIMEOUT_MS) {
                    if (idleMs >= IDLE_TIMEOUT_MS) {
                        log.warn("音频流长时间无数据，主动结束识别");
                    }
                    appendText(finalResult, readField(recognizer.getFinalResult(), "text"));
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("Vosk流式识别过程中发生错误", e);
            failureReason.set(SttResult.FAILURE_LOCAL_ERROR);
        }
    }

    private static String readField(String json, String field) {
        return new JSONObject(json).optString(field, "").replaceAll("\\s+", "");
    }

    private static void appendText(StringBuilder builder, String text) {
        if (!text.isEmpty()) {
            builder.append(text);
        }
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
