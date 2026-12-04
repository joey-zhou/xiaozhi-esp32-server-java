package com.xiaozhi.ai.tts.providers;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import com.xiaozhi.ai.tts.TtsFailedException;
import com.xiaozhi.ai.tts.TtsOverloadException;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.XiaozhiTtsOptions;
import com.xiaozhi.ai.utils.LocalInferenceBudget;
import com.xiaozhi.ai.utils.LocalInferenceBudget.Kind;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.monitoring.CountingRejectionHandler;
import com.xiaozhi.utils.AudioUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.FilenameFilter;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 基于 sherpa-onnx 的本地语音合成服务（VITS / Kokoro / Matcha），voiceName 格式为 modelDir:modelType:speakerId。
 * 推理统一经共享合成池限并发与超时准入，防止多线程超发拖垮 RTF。
 */
@Slf4j
public class SherpaOnnxTtsService implements TtsService {
    private static final String PROVIDER_NAME = "sherpa-onnx";

    // 缓存 OfflineTts 实例，避免重复加载模型（key = modelPath:modelType），进程内长期持有
    // 实例一旦放入就不再移除、不调用 release()。release() 会 delete native 指针，
    // 与正在执行的 generate 并发即 use-after-free，直接 SIGSEGV 崩掉整个 JVM
    // 实例只能经由本 Map 发布，由 ConcurrentHashMap 保证 native 指针对其他线程可见
    // 模型文件被替换后需重启进程才生效
    private static final Map<String, OfflineTts> ttsCache = new ConcurrentHashMap<>();

    // 单条许可对应的排队位数，乘出来的队列深度与 WAIT_TIMEOUT_MS 的等待上限量级一致
    private static final int QUEUE_PER_PERMIT = 8;
    // 队列的物理容量按并发可能涨到的最大值留足，实际排队上限随当前并发在提交时判
    private static final int QUEUE_CAPACITY = Runtime.getRuntime().availableProcessors() * QUEUE_PER_PERMIT;
    // 排队等待上限缺省值，超过则本句已不可能在用户容忍时间内播出
    private static final long DEFAULT_WAIT_TIMEOUT_MS = 8000;

    private static final CountingRejectionHandler REJECTION_HANDLER =
            new CountingRejectionHandler(new ThreadPoolExecutor.AbortPolicy());
    // 累计放弃的句子数，本版没有指标导出，只在测试里可见
    private static final AtomicLong droppedCount = new AtomicLong();
    private static volatile ThreadPoolExecutor synthExecutor;
    private static volatile long waitTimeoutMs = DEFAULT_WAIT_TIMEOUT_MS;
    // 单次合成的 onnxruntime 线程数，进程级配置，由 SherpaTtsConfig 启动时设定
    private static volatile int synthNumThreads = 1;

    private final XiaozhiTtsOptions options;
    private final String outputPath;

    // 模型目录路径
    private final String modelPath;
    // 模型类型：kokoro, vits, matcha
    private final String modelType;
    // Speaker ID
    private final int speakerId;

    public SherpaOnnxTtsService(
            ConfigBO config,
            String voiceName,
            Double pitch,
            Double speed,
            String outputPath,
            String ttsModelsDir) {
        this.options = XiaozhiTtsOptions.builder().voiceName(voiceName).pitch(pitch).speed(speed).build();
        this.outputPath = outputPath;

        // 解析 voiceName，格式：modelDir:modelType:speakerId
        // 如：vits-melo-tts-zh_en:vits:0、kokoro-multi-lang:kokoro:3
        String[] parts = voiceName != null ? voiceName.split(":") : new String[]{};
        if (parts.length != 3) {
            throw new IllegalArgumentException("voiceName 格式错误，期望 modelDir:modelType:speakerId，实际: " + voiceName);
        }
        this.modelPath = Path.of(ttsModelsDir).toAbsolutePath().normalize().resolve(parts[0]).toString();
        this.modelType = parts[1].toLowerCase();
        this.speakerId = parseSpeakerId(parts[2]);
    }

    private int parseSpeakerId(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    @Override
    public XiaozhiTtsOptions getOptions() {
        return options;
    }

    @MonitoredOperation(name = "xiaozhi.tts")
    @Override
    public Path textToSpeech(String text) throws Exception {
        try {
            OfflineTts tts = getOrCreateTts();
            float ttsSpeed = (getSpeed() != null) ? getSpeed().floatValue() : 1.0f;

            // 推理在池内，后面的转码与落盘在池外，工作线程只占住真正抢 CPU 的那一段
            GeneratedAudio audio = generateWithAdmission(tts, text, ttsSpeed);

            if (audio == null || audio.getSamples() == null || audio.getSamples().length == 0) {
                throw new TtsFailedException("sherpa-onnx 语音合成返回空音频，模型路径: " + modelPath);
            }

            // 将 float[] samples 转为 16-bit PCM byte[]
            byte[] pcmData = AudioUtils.floatToPcm16(audio.getSamples());

            // 如果采样率不是16000，需要重采样
            int sampleRate = audio.getSampleRate();
            if (sampleRate != AudioUtils.SAMPLE_RATE) {
                pcmData = AudioUtils.resamplePcm(pcmData, sampleRate, AudioUtils.SAMPLE_RATE);
            }

            // 保存为 WAV 文件
            Path outPath = Path.of(outputPath, getAudioFileName());
            AudioUtils.saveAsWav(outPath, pcmData);

            return outPath;
        } catch (TtsOverloadException e) {
            throw e;
        } catch (Exception e) {
            throw new TtsFailedException("本地语音合成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 不得绕开本方法直接调 generate：不限并发时 N 句同时合成会开出 N×numThreads 条 native 线程抢核。
     */
    private GeneratedAudio generateWithAdmission(OfflineTts tts, String text, float speed) throws Exception {
        return submitWithAdmission(() -> {
            long start = System.nanoTime();
            GeneratedAudio generated = tts.generate(text, speakerId, speed);
            recordGenerate(start, generated);
            return generated;
        });
    }

    /**
     * 送进合成线程池并等结果。队列已满或排队超过等待上限即放弃本次，抛 {@link TtsOverloadException}。
     */
    static <T> T submitWithAdmission(Callable<T> task) throws Exception {
        LocalInferenceBudget.shared().touch(Kind.TTS);
        FutureTask<T> future = new FutureTask<>(task);
        try {
            ThreadPoolExecutor executor = executor();
            if (executor.getQueue().size() >= executor.getMaximumPoolSize() * QUEUE_PER_PERMIT) {
                REJECTION_HANDLER.rejectedExecution(future, executor);
            }
            executor.execute(future);
        } catch (RejectedExecutionException e) {
            droppedCount.incrementAndGet();
            throw new TtsOverloadException("本地合成排队已满，跳过本次合成");
        }
        long timeout = waitTimeoutMs;
        try {
            return future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 已进 JNI 的任务打断不了，cancel(false) 只撤掉还在排队的，避免白跑
            future.cancel(false);
            droppedCount.incrementAndGet();
            throw new TtsOverloadException("本地合成排队超过 " + timeout + "ms，跳过本次合成");
        } catch (InterruptedException e) {
            future.cancel(false);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof Exception ex ? ex : new Exception(cause);
        }
    }

    private static void recordGenerate(long startNanos, GeneratedAudio audio) {
        long elapsedNanos = System.nanoTime() - startNanos;
        if (audio == null || audio.getSamples() == null || audio.getSamples().length == 0) {
            return;
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        float audioDuration = audio.getSamples().length / (float) audio.getSampleRate();
        log.debug("sherpa-onnx 语音合成完成 - 耗时: {}ms, 音频时长: {}s, RTF: {}",
                elapsedMs, String.format("%.2f", audioDuration),
                String.format("%.3f", (elapsedMs / 1000.0f) / audioDuration));
    }

    /**
     * 建合成线程池，由 {@code SherpaTtsConfig} 启动时调一次。
     * maxConcurrent 非正数时并发跟随本地推理核预算，waitTimeout 非正数时用缺省 8 秒。
     */
    public static synchronized void configure(int maxConcurrent, int numThreads, long waitTimeout) {
        synthNumThreads = Math.max(1, numThreads);
        waitTimeoutMs = waitTimeout > 0 ? waitTimeout : DEFAULT_WAIT_TIMEOUT_MS;
        if (synthExecutor == null) {
            synthExecutor = createExecutor(maxConcurrent > 0 ? maxConcurrent : budgetedConcurrency());
        }
        if (maxConcurrent <= 0) {
            LocalInferenceBudget.shared().bind(Kind.TTS, cores -> resize(synthConcurrency(cores, synthNumThreads)));
        }
    }

    /** 同时合成的句数。每句占 numThreads 个核，句数 × numThreads 不得超过分到的核数 */
    static int synthConcurrency(int cores, int numThreads) {
        return Math.max(1, cores / Math.max(1, numThreads));
    }

    private static int budgetedConcurrency() {
        return synthConcurrency(LocalInferenceBudget.shared().coresFor(Kind.TTS), synthNumThreads);
    }

    /** 收缩时先降 core 再降 max，扩张时反过来，否则 core 大于 max 会抛 IllegalArgumentException */
    private static synchronized void resize(int concurrency) {
        ThreadPoolExecutor executor = executor();
        if (concurrency == executor.getMaximumPoolSize()) {
            return;
        }
        if (concurrency < executor.getMaximumPoolSize()) {
            executor.setCorePoolSize(concurrency);
            executor.setMaximumPoolSize(concurrency);
        } else {
            executor.setMaximumPoolSize(concurrency);
            executor.setCorePoolSize(concurrency);
        }
    }

    private static ThreadPoolExecutor executor() {
        ThreadPoolExecutor executor = synthExecutor;
        if (executor != null) {
            return executor;
        }
        synchronized (SherpaOnnxTtsService.class) {
            if (synthExecutor == null) {
                synthExecutor = createExecutor(budgetedConcurrency());
            }
            return synthExecutor;
        }
    }

    private static ThreadPoolExecutor createExecutor(int maxConcurrent) {
        log.info("sherpa-onnx TTS 合成线程池就绪 - 并发上限: {}, 排队上限: {}",
                maxConcurrent, maxConcurrent * QUEUE_PER_PERMIT);
        // 平台线程：推理在 JNI 里长时间占着 CPU，放虚拟线程会把载体线程钉死
        return new ThreadPoolExecutor(
                maxConcurrent, maxConcurrent,
                0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(Math.max(QUEUE_CAPACITY, maxConcurrent * QUEUE_PER_PERMIT)),
                r -> {
                    Thread t = new Thread(r, "sherpa-tts-worker");
                    t.setDaemon(true);
                    return t;
                },
                REJECTION_HANDLER);
    }

    /**
     * 获取或创建 OfflineTts 实例（带缓存）
     */
    private OfflineTts getOrCreateTts() {
        String cacheKey = modelPath + ":" + modelType;
        return ttsCache.computeIfAbsent(cacheKey, k -> createTts());
    }

    /**
     * 根据模型类型创建 OfflineTts 实例
     */
    private OfflineTts createTts() {
        log.info("初始化 sherpa-onnx TTS 模型 - 类型: {}, 路径: {}, 线程数: {}", modelType, modelPath, synthNumThreads);

        OfflineTtsModelConfig.Builder modelConfigBuilder = OfflineTtsModelConfig.builder()
                .setNumThreads(synthNumThreads)
                .setDebug(false)
                .setProvider("cpu");

        OfflineTtsConfig.Builder ttsConfigBuilder = OfflineTtsConfig.builder();
        File dir = new File(modelPath);

        switch (modelType) {
            case "kokoro" -> modelConfigBuilder.setKokoro(OfflineTtsKokoroModelConfig.builder()
                    .setModel(findFile(dir, "model.onnx"))
                    .setVoices(findFile(dir, "voices.bin"))
                    .setTokens(findFile(dir, "tokens.txt"))
                    .setDataDir(findDir(dir, "espeak-ng-data"))
                    .setLexicon(joinMatchingFiles(dir, (d, n) -> n.startsWith("lexicon") && n.endsWith(".txt")))
                    .build());
            case "vits" -> {
                modelConfigBuilder.setVits(OfflineTtsVitsModelConfig.builder()
                        .setModel(findFile(dir, "model.onnx"))
                        .setTokens(findFile(dir, "tokens.txt"))
                        .setLexicon(findFileOptional(dir, "lexicon.txt"))
                        .setDataDir(findDirOptional(dir, "espeak-ng-data"))
                        .setDictDir(findDirOptional(dir, "dict"))
                        .build());
                applyRuleFsts(dir, ttsConfigBuilder);
            }
            case "matcha" -> {
                modelConfigBuilder.setMatcha(OfflineTtsMatchaModelConfig.builder()
                        .setAcousticModel(findFileByPattern(dir, "model-steps"))
                        .setVocoder(findFileByPattern(dir, "vocoder", "vocos"))
                        .setTokens(findFile(dir, "tokens.txt"))
                        .setLexicon(findFileOptional(dir, "lexicon.txt"))
                        .setDataDir(findDirOptional(dir, "espeak-ng-data"))
                        .setDictDir(findDirOptional(dir, "dict"))
                        .build());
                applyRuleFsts(dir, ttsConfigBuilder);
            }
            default -> throw new IllegalStateException("不支持的 sherpa-onnx TTS 模型类型: " + modelType);
        }
        return new OfflineTts(ttsConfigBuilder.setModel(modelConfigBuilder.build()).build());
    }

    private static void applyRuleFsts(File dir, OfflineTtsConfig.Builder builder) {
        String ruleFsts = joinMatchingFiles(dir, (d, n) -> n.endsWith(".fst"));
        if (!ruleFsts.isEmpty()) {
            builder.setRuleFsts(ruleFsts);
        }
    }

    private static String findFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            throw new IllegalStateException("模型文件不存在: " + f.getAbsolutePath());
        }
        return f.getAbsolutePath();
    }

    private static String findFileOptional(File dir, String name) {
        File f = new File(dir, name);
        return f.exists() ? f.getAbsolutePath() : "";
    }

    private static String findDir(File dir, String name) {
        File d = new File(dir, name);
        if (!d.isDirectory()) {
            throw new IllegalStateException("模型目录不存在: " + d.getAbsolutePath());
        }
        return d.getAbsolutePath();
    }

    private static String findDirOptional(File dir, String name) {
        File d = new File(dir, name);
        return d.isDirectory() ? d.getAbsolutePath() : "";
    }

    private static String findFileByPattern(File dir, String... patterns) {
        File[] files = dir.listFiles((d, n) -> {
            if (!n.endsWith(".onnx")) {
                return false;
            }
            for (String p : patterns) {
                if (n.contains(p)) {
                    return true;
                }
            }
            return false;
        });
        if (files == null || files.length == 0) {
            throw new IllegalStateException("未找到匹配 " + Arrays.toString(patterns) + " 的 .onnx 文件，目录: " + dir.getAbsolutePath());
        }
        return files[0].getAbsolutePath();
    }

    private static String joinMatchingFiles(File dir, FilenameFilter filter) {
        File[] files = dir.listFiles(filter);
        if (files == null || files.length == 0) {
            return "";
        }
        return Arrays.stream(files).map(File::getAbsolutePath).collect(Collectors.joining(","));
    }
}
