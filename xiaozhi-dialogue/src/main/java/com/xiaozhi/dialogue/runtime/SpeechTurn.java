package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.stt.SttResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 一次说话的生命周期状态：承载多段 STT 换流拼接、跨段首字打断、下发保序与本轮用户录音落盘结果。
 */
@Slf4j
public final class SpeechTurn {

    private final List<Segment> segments = new CopyOnWriteArrayList<>();
    private final AtomicBoolean bargeIn = new AtomicBoolean(false);

    /** 中间段进度文本与整句下发互斥，防止整句先到后被滞后进度文本覆盖 */
    private final ReentrantLock announceLock = new ReentrantLock();
    private boolean finalAnnounced;

    private volatile UserSpeechAudio audio;

    public Segment newSegment(Sinks.Many<byte[]> sink) {
        Segment segment = new Segment(sink);
        segments.add(segment);
        return segment;
    }

    /** 正在识别的那一段，还没起段时为 null */
    public Segment currentSegment() {
        return segments.isEmpty() ? null : segments.get(segments.size() - 1);
    }

    public AtomicBoolean bargeIn() {
        return bargeIn;
    }

    public void attachAudio(UserSpeechAudio audio) {
        this.audio = audio;
    }

    /** 这次说话的录音落盘结果，识别出整句后才有 */
    public UserSpeechAudio audio() {
        return audio;
    }

    /** 在下发锁内登记中间换流段终稿并上报进度，若整句已先行下发则跳过以防半句覆盖 */
    public void completeRotated(Segment segment, SttResult sttResult, Consumer<String> announcer) {
        announceLock.lock();
        try {
            segment.complete(sttResult);
            String soFar = textSoFar();
            if (!finalAnnounced && StringUtils.hasText(soFar)) {
                announcer.accept(soFar);
            }
        } finally {
            announceLock.unlock();
        }
    }

    /** 在下发锁内发送最终整句文本 */
    public void announceFinal(String text, Consumer<String> announcer) {
        announceLock.lock();
        try {
            finalAnnounced = true;
            announcer.accept(text);
        } finally {
            announceLock.unlock();
        }
    }

    /** 已换流各段中终稿已到的文本按顺序拼接，遇到还没出终稿的段就停 */
    String textSoFar() {
        StringBuilder text = new StringBuilder();
        for (Segment segment : segments) {
            if (!segment.rotated) {
                break;
            }
            SttResult result = segment.result.getNow(null);
            if (result == null) {
                break;
            }
            appendText(text, result);
        }
        return text.toString();
    }

    /** 汇总多段 STT 换流识别结果并保留情绪，前段超时则跳过以防卡死 */
    public SttResult merge(Segment last, SttResult lastResult, Duration wait) {
        if (segments.size() == 1) {
            return lastResult;
        }
        StringBuilder text = new StringBuilder();
        SttResult emotional = null;
        for (Segment segment : segments) {
            SttResult result = segment == last ? lastResult : awaitSegment(segment, wait);
            if (result == null) {
                continue;
            }
            appendText(text, result);
            if (result.hasEmotion()) {
                emotional = result;
            }
        }
        String merged = text.toString();
        String failureReason = merged.isBlank() && lastResult != null ? lastResult.failureReason() : null;
        return emotional != null
                ? new SttResult(merged, emotional.emotion(), emotional.emotionScore(),
                        emotional.emotionDegree(), emotional.emotionDegreeScore(), failureReason)
                : new SttResult(merged, null, null, null, null, failureReason);
    }

    private static SttResult awaitSegment(Segment segment, Duration wait) {
        try {
            return segment.result.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("前面一段识别在 {}ms 内没有终稿，拼接时跳过", wait.toMillis());
            return null;
        }
    }

    /** 各段交出的 PCM 按说话顺序拼起来；识别先于收句出终稿时由 unfinished 补上最后一段 */
    public List<byte[]> collectPcm(Supplier<List<byte[]>> unfinished) {
        List<byte[]> all = new ArrayList<>();
        for (Segment segment : segments) {
            if (segment.hasPcm()) {
                all.addAll(segment.pcm);
            } else if (segment == currentSegment()) {
                all.addAll(unfinished.get());
            }
        }
        return all;
    }

    private static void appendText(StringBuilder text, SttResult result) {
        if (StringUtils.hasText(result.text())) {
            text.append(result.text().trim());
        }
    }

    /** 一条 STT 流覆盖的音频段 */
    public static final class Segment {
        private final Sinks.Many<byte[]> sink;
        private final CompletableFuture<SttResult> result = new CompletableFuture<>();
        private volatile boolean rotated;
        private volatile boolean ended;
        private volatile List<byte[]> pcm = List.of();

        private Segment(Sinks.Many<byte[]> sink) {
            this.sink = sink;
        }

        public Sinks.Many<byte[]> sink() {
            return sink;
        }

        /** 本段已因到时长上限换流，之后它的终稿只拼接不回答 */
        public boolean isRotated() {
            return rotated;
        }

        /** 换流或收句时交出的本段整段 PCM，供失败重放与落盘 */
        public List<byte[]> pcm() {
            return pcm;
        }

        public boolean hasPcm() {
            return rotated || ended;
        }

        /** 要在终结本段音频流之前调用，段线程从 stream 返回时才看得到 */
        public void markRotated(List<byte[]> segmentPcm) {
            this.pcm = segmentPcm != null ? List.copyOf(segmentPcm) : List.of();
            this.rotated = true;
        }

        /** 收句时交出本段 PCM，要在终结本段音频流之前调用 */
        public void markEnded(List<byte[]> segmentPcm) {
            this.pcm = segmentPcm != null ? List.copyOf(segmentPcm) : List.of();
            this.ended = true;
        }

        public void complete(SttResult sttResult) {
            result.complete(sttResult != null ? sttResult : SttResult.textOnly(""));
        }
    }
}
