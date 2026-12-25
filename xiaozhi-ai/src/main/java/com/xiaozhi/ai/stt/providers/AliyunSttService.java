package com.xiaozhi.ai.stt.providers;

import com.alibaba.dashscope.audio.asr.recognition.Recognition;
import com.alibaba.dashscope.audio.asr.recognition.RecognitionParam;
import com.alibaba.dashscope.audio.asr.translation.TranslationRecognizerParam;
import com.alibaba.dashscope.audio.asr.translation.TranslationRecognizerRealtime;
import com.alibaba.dashscope.audio.asr.translation.results.TranslationRecognizerResult;
import com.alibaba.dashscope.audio.omni.OmniRealtimeCallback;
import com.alibaba.dashscope.audio.omni.OmniRealtimeConfig;
import com.alibaba.dashscope.audio.omni.OmniRealtimeConversation;
import com.alibaba.dashscope.audio.omni.OmniRealtimeModality;
import com.alibaba.dashscope.audio.omni.OmniRealtimeParam;
import com.alibaba.dashscope.audio.omni.OmniRealtimeTranscriptionParam;
import com.alibaba.dashscope.common.ResultCallback;
import com.alibaba.dashscope.exception.NoApiKeyException;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.utils.DashScopeEndpoints;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.AudioUtils;
import io.reactivex.BackpressureStrategy;
import io.reactivex.Flowable;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 阿里云百炼流式语音识别服务，支持 Paraformer / Fun-ASR、Gummy、Qwen-ASR 三类模型。
 */
@Slf4j
public class AliyunSttService implements SttService {

    private static final String PROVIDER_NAME = "aliyun";
    private static final long RECOGNITION_TIMEOUT_SECONDS = 90;

    private final String apiKey;
    private final String model;
    /** 配置的 apiUrl 换算出的实时识别地址；Paraformer / Fun-ASR / Gummy 的 SDK 没有按次指定地址的入口，只连国内默认地址 */
    private final String realtimeUrl;

    public AliyunSttService(ConfigBO config) {
        this.apiKey = config.getApiKey();
        this.model = config.getConfigName();
        this.realtimeUrl = DashScopeEndpoints.realtime(config.getApiUrl());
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
        String lower = model.toLowerCase();
        try {
            if (lower.contains("gummy")) {
                return streamGummy(audioSink, onPartialText);
            }
            if (lower.contains("qwen") && lower.contains("realtime")) {
                return streamQwen(audioSink, onPartialText);
            }
            String actualModel = model;
            if (!lower.contains("paraformer") && !lower.contains("fun-asr")) {
                actualModel = "paraformer-realtime-v2";
                log.warn("未识别的模型类型: {}，使用默认模型: {}", model, actualModel);
            }
            return streamParaformer(audioSink, actualModel, onPartialText);
        } catch (Exception e) {
            log.warn("使用{}模型语音识别失败", model, e);
            return SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
        }
    }

    /** 8k 系列固定 8000Hz，其余保持 16000Hz */
    static int requiredSampleRate(String modelName) {
        return modelName.toLowerCase().contains("8k") ? 8000 : AudioUtils.SAMPLE_RATE;
    }

    private SttResult streamParaformer(Flux<byte[]> audioSink, String modelName, Consumer<String> onPartialText) {
        var recognizer = new Recognition();
        AtomicReference<String> failureReason = new AtomicReference<>();

        int sampleRate = requiredSampleRate(modelName);
        Flux<byte[]> audioForModel = sampleRate == AudioUtils.SAMPLE_RATE
                ? audioSink
                : audioSink.map(pcm -> AudioUtils.resamplePcm(pcm, AudioUtils.SAMPLE_RATE, sampleRate));

        var param = RecognitionParam.builder()
                .model(modelName)
                .format("pcm")
                .sampleRate(sampleRate)
                .apiKey(apiKey)
                .build();

        var recognition = Flux.<SttResult>create(sink -> {
            try {
                Flowable<ByteBuffer> upstream = Flowable.create(emitter -> audioForModel.subscribe(
                        chunk -> emitter.onNext(ByteBuffer.wrap(chunk)),
                        emitter::onError,
                        emitter::onComplete), BackpressureStrategy.BUFFER);
                recognizer.streamCall(param, upstream)
                        .timeout(RECOGNITION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .subscribe(
                                result -> {
                                    String text = result.getSentence().getText();
                                    if (result.isSentenceEnd()) {
                                        sink.next(SttResult.withEmotion(text,
                                                result.getSentence().getEmoTag(),
                                                result.getSentence().getEmoConfidence()));
                                    }
                                    notifyPartial(onPartialText, text);
                                },
                                error -> {
                                    log.warn("流式识别过程中发生错误({})", modelName, error);
                                    failureReason.set(SttResult.FAILURE_UPSTREAM_ERROR);
                                    sink.complete();
                                },
                                sink::complete);
            } catch (Exception e) {
                sink.error(e);
            }
        });

        try {
            return recognition.reduce(new ResultAccumulator(), ResultAccumulator::add)
                    .blockOptional()
                    .map(ResultAccumulator::toResult)
                    .orElse(SttResult.textOnly(""))
                    .withFailure(failureReason.get());
        } finally {
            // 主动关 WebSocket，避免连接进入无引用状态滞留 61 秒
            try {
                recognizer.getDuplexApi().close(1000, "completed");
            } catch (Exception ignored) {
            }
        }
    }

    /** 合并多句结果：拼接文本，情感取置信度最高的一句 */
    private static final class ResultAccumulator {
        private final StringBuilder text = new StringBuilder();
        private String topEmotion;
        private Double topScore;

        ResultAccumulator add(SttResult result) {
            text.append(result.text());
            if (result.hasEmotion() && result.emotionScore() != null
                    && (topScore == null || result.emotionScore() > topScore)) {
                topEmotion = result.emotion();
                topScore = result.emotionScore();
            }
            return this;
        }

        SttResult toResult() {
            return topEmotion != null
                    ? SttResult.withEmotion(text.toString(), topEmotion, topScore)
                    : SttResult.textOnly(text.toString());
        }
    }

    private SttResult streamGummy(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
        StringBuilder result = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean hasError = new AtomicBoolean();

        var param = TranslationRecognizerParam.builder()
                .apiKey(apiKey)
                .model(model)
                .format("pcm")
                .sampleRate(AudioUtils.SAMPLE_RATE)
                .transcriptionEnabled(true)
                .sourceLanguage("auto")
                .build();

        ResultCallback<TranslationRecognizerResult> callback = new ResultCallback<>() {
            @Override
            public void onEvent(TranslationRecognizerResult recognizerResult) {
                try {
                    if (recognizerResult.getTranscriptionResult() == null) {
                        return;
                    }
                    String text = recognizerResult.getTranscriptionResult().getText();
                    if (recognizerResult.isSentenceEnd()) {
                        synchronized (result) {
                            result.append(text);
                        }
                    }
                    notifyPartial(onPartialText, text);
                } catch (Exception e) {
                    log.error("处理识别结果时发生错误", e);
                }
            }

            @Override
            public void onComplete() {
                latch.countDown();
            }

            @Override
            public void onError(Exception e) {
                log.warn("语音识别错误({})", model, e);
                hasError.set(true);
                latch.countDown();
            }
        };

        TranslationRecognizerRealtime translator = new TranslationRecognizerRealtime();
        boolean completed = false;
        try {
            translator.call(param, callback);
            audioSink.subscribe(
                    chunk -> {
                        try {
                            translator.sendAudioFrame(ByteBuffer.wrap(chunk));
                        } catch (Exception e) {
                            log.warn("发送音频数据时发生错误", e);
                        }
                    },
                    error -> {
                        log.warn("音频流错误", error);
                        translator.stop();
                        latch.countDown();
                    },
                    translator::stop);
            completed = latch.await(RECOGNITION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!completed) {
                log.warn("语音识别超时({})", model);
            }
        } catch (Exception e) {
            log.error("流式识别过程中发生错误({})", model, e);
            hasError.set(true);
        } finally {
            try {
                translator.getDuplexApi().close(1000, "bye");
            } catch (Exception e) {
                log.warn("关闭连接时发生错误", e);
            }
        }

        SttResult sttResult = SttResult.textOnly(result.toString());
        if (hasError.get()) {
            sttResult = sttResult.withFailure(SttResult.FAILURE_UPSTREAM_ERROR);
        }
        return completed ? sttResult : sttResult.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT);
    }

    private SttResult streamQwen(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
        StringBuilder result = new StringBuilder();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean hasError = new AtomicBoolean();
        AtomicBoolean isCompleted = new AtomicBoolean();
        AtomicReference<OmniRealtimeConversation> conversationRef = new AtomicReference<>();
        boolean completed = false;

        OmniRealtimeParam param = OmniRealtimeParam.builder()
                .model(model)
                .url(realtimeUrl)
                .apikey(apiKey)
                .build();
        try {
            OmniRealtimeConversation conversation = new OmniRealtimeConversation(
                    param, newQwenCallback(result, onPartialText, isCompleted, conversationRef, latch));
            conversationRef.set(conversation);
            try {
                conversation.connect();
            } catch (NoApiKeyException e) {
                log.error("API Key 无效", e);
                return SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
            }

            OmniRealtimeTranscriptionParam transcriptionParam = new OmniRealtimeTranscriptionParam();
            transcriptionParam.setInputAudioFormat("pcm");
            transcriptionParam.setInputSampleRate(AudioUtils.SAMPLE_RATE);
            // 关闭服务端 VAD，音频流结束时手动 commit 触发识别
            OmniRealtimeConfig config = OmniRealtimeConfig.builder()
                    .modalities(Collections.singletonList(OmniRealtimeModality.TEXT))
                    .transcriptionConfig(transcriptionParam)
                    .enableTurnDetection(false)
                    .build();
            conversation.updateSession(config);

            audioSink.subscribe(
                    chunk -> {
                        try {
                            conversation.appendAudio(Base64.getEncoder().encodeToString(chunk));
                        } catch (Exception e) {
                            log.warn("发送音频数据时发生错误", e);
                        }
                    },
                    error -> {
                        log.warn("音频流错误", error);
                        closeQwen(conversation, "error");
                        releaseLatch(isCompleted, latch);
                    },
                    () -> {
                        if (!isCompleted.get()) {
                            conversation.commit();
                        }
                    });

            completed = latch.await(RECOGNITION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!completed) {
                log.warn("语音识别超时({})", model);
                closeQwen(conversation, "timeout");
            }
        } catch (Exception e) {
            log.error("流式识别过程中发生错误({})", model, e);
            hasError.set(true);
            closeQwen(conversationRef.get(), "error");
        }

        SttResult sttResult = SttResult.textOnly(result.toString());
        if (hasError.get()) {
            sttResult = sttResult.withFailure(SttResult.FAILURE_UPSTREAM_ERROR);
        }
        return completed ? sttResult : sttResult.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT);
    }

    private static OmniRealtimeCallback newQwenCallback(StringBuilder result, Consumer<String> onPartialText,
                                                        AtomicBoolean isCompleted,
                                                        AtomicReference<OmniRealtimeConversation> conversationRef,
                                                        CountDownLatch latch) {
        return new OmniRealtimeCallback() {
            @Override
            public void onOpen() {
            }

            @Override
            public void onEvent(JsonObject message) {
                switch (optString(message, "type")) {
                    // 增量事件名按模型族分两套：asr-realtime 用 .text，omni-realtime 用 .delta
                    case "conversation.item.input_audio_transcription.text",
                            "conversation.item.input_audio_transcription.delta" ->
                            notifyPartial(onPartialText, optString(message, "text") + optString(message, "stash"));
                    case "conversation.item.input_audio_transcription.completed" -> {
                        String transcript = optString(message, "transcript");
                        synchronized (result) {
                            result.append(transcript);
                        }
                        notifyPartial(onPartialText, transcript);
                        OmniRealtimeConversation conv = conversationRef.get();
                        if (conv != null && !isCompleted.get() && !closeQwen(conv, "transcription_completed")) {
                            releaseLatch(isCompleted, latch);
                        }
                    }
                    case "response.done" -> releaseLatch(isCompleted, latch);
                    default -> { }
                }
            }

            @Override
            public void onClose(int code, String reason) {
                log.debug("Qwen 语音识别连接关闭 - code: {}, reason: {}", code, reason);
                releaseLatch(isCompleted, latch);
            }
        };
    }

    private static boolean closeQwen(OmniRealtimeConversation conversation, String reason) {
        if (conversation == null) {
            return true;
        }
        try {
            conversation.close(1000, reason);
            return true;
        } catch (Exception e) {
            log.warn("关闭连接时发生错误", e);
            return false;
        }
    }

    private static void releaseLatch(AtomicBoolean isCompleted, CountDownLatch latch) {
        if (isCompleted.compareAndSet(false, true)) {
            latch.countDown();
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

    private static String optString(JsonObject message, String field) {
        JsonElement element = message.get(field);
        return element == null || element.isJsonNull() ? "" : element.getAsString();
    }
}
