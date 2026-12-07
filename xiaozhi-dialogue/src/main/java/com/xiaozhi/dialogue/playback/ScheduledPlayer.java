package com.xiaozhi.dialogue.playback;

import com.xiaozhi.ai.tts.SpeechText;
import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 基于虚拟线程的 60ms 绝对时间轴音频播放器：前 3 帧预缓冲（-180ms），句间/暂停/断流补静音保持连续时间轴。
 * <p>
 * 锁顺序固定为 {@code fluxDisposable -> encodeLock -> pauseLock}，不得反向嵌套。
 */
@Slf4j
public class ScheduledPlayer extends Player {

    private static final long FRAME_INTERVAL_NS = AudioUtils.OPUS_FRAME_DURATION_MS * 1_000_000L;
    /** 前 3 帧预缓冲，避免设备端等待数据产生破音 */
    private static final long BURST_OFFSET_NS = -FRAME_INTERVAL_NS * 3;
    /** 队列排空后等待设备播完预缓冲 3 帧再发 tts stop */
    private static final long STOP_DRAIN_WAIT_MS = 180;
    private static final int DEFAULT_GAP_FRAMES = 4;
    private static final long MAX_LAG_NS = 500 * 1_000_000L;
    private static final long LAG_LOG_INTERVAL_NS = 5_000_000_000L;
    /** 句子间隔标记（空帧），发送线程遇到时转为句间静音帧 */
    private static final Frame SENTENCE_GAP_MARKER = new Frame(new Speech(new byte[0]), null, null, null);

    /**
     * @param finished 非空时是「某次 play 的帧到此为止」的标记，发送线程发到它就记这次播完，本身不下发
     */
    private record Frame(Speech speech, ReplyTag tag, byte[] referencePcm, CompletableFuture<PlaybackResult> finished) {
        static Frame endOf(CompletableFuture<PlaybackResult> finished) {
            return new Frame(null, null, null, finished);
        }
    }

    private record QueuedFlux(Flux<Speech> flux, ReplyTag tag, CompletableFuture<PlaybackResult> finished) {}

    /** Burst 模式状态，仅发送线程推进，跨轮重置在 fluxDisposable 监视器下执行 */
    private long startTimestamp;
    private long playPosition = BURST_OFFSET_NS;
    private volatile long lastLagLogNs = Long.MIN_VALUE;

    private final Deque<Frame> frameQueue = new ConcurrentLinkedDeque<>();
    /** Flux 队列，增删须持有 fluxDisposable 监视器 */
    private final Queue<QueuedFlux> fluxQueue = new ConcurrentLinkedQueue<>();
    /** 兼作订阅生命周期锁 */
    private final AtomicReference<Disposable> fluxDisposable = new AtomicReference<>();
    private volatile boolean running;
    private volatile Thread senderThread;

    // 暂停下发：用户开口后先停住，等识别终稿决定续播还是真打断
    private final ReentrantLock pauseLock = new ReentrantLock();
    private final Condition pauseResumed = pauseLock.newCondition();
    private volatile boolean paused;
    /** 待下发的句间静音帧数，修改须持有 pauseLock */
    private volatile int gapFramesRemaining;
    private long pauseDeadlineNs;
    private long pauseStartNs;

    /** 每次 stop() 递增，拦截旧订阅的迟到回调帧 */
    private final AtomicInteger generation = new AtomicInteger();
    /** 还没有结果的各次 play：帧发完时记 COMPLETED，stop 或发送出错时一并记 STOPPED */
    private final Set<CompletableFuture<PlaybackResult>> unfinished = ConcurrentHashMap.newKeySet();
    /** 编码与入队互斥锁，与 stop() 清队列/丢残样整体互斥 */
    private final Object encodeLock = new Object();

    public ScheduledPlayer(ChatSession session, MessageSender messageService) {
        super(session, messageService);
    }

    @Override
    public CompletableFuture<PlaybackResult> play(Flux<Speech> speechFlux, ReplyTag tag) {
        CompletableFuture<PlaybackResult> finished = new CompletableFuture<>();
        synchronized (fluxDisposable) {
            unfinished.add(finished);
            if (fluxDisposable.get() == null) {
                subscribe(speechFlux, tag, finished);
                startSenderIfNeeded();
            } else {
                fluxQueue.offer(new QueuedFlux(speechFlux, tag, finished));
            }
        }
        return finished;
    }

    private void startSenderIfNeeded() {
        if (!running) {
            running = true;
            senderThread = Thread.startVirtualThread(this::sendFramesLoop);
        }
    }

    /** 订阅音频流，调用方须持有 fluxDisposable 监视器 */
    private void subscribe(Flux<Speech> speechFlux, ReplyTag tag, CompletableFuture<PlaybackResult> finished) {
        // 一帧都没出就结束（合成失败、空流）算没播
        AtomicBoolean produced = new AtomicBoolean();
        int myGeneration = generation.get();
        AtomicReference<String> pendingText = new AtomicReference<>();

        Disposable disposable = speechFlux.subscribeOn(Schedulers.boundedElastic()).subscribe(
                speech -> onSpeech(speech, myGeneration, tag, produced, pendingText),
                error -> onStreamError(error, myGeneration, produced, finished),
                () -> onStreamComplete(myGeneration, tag, produced, pendingText, finished));

        // 订阅过程跨过打断时不能把已作废的句柄写回，否则后续 play() 永远只排队不订阅
        if (myGeneration != generation.get()) {
            disposable.dispose();
            return;
        }
        fluxDisposable.set(disposable);
    }

    private void onSpeech(Speech speech, int myGeneration, ReplyTag tag, AtomicBoolean produced,
                          AtomicReference<String> pendingText) {
        synchronized (encodeLock) {
            if (myGeneration != generation.get()) {
                return;
            }
            session.setLastActivityTime(DateUtils.instant());
            produced.set(true);
            if (speech.isOpusEncoded()) {
                if (StringUtils.hasText(speech.getText())) {
                    flushPreviousSentence(pendingText, tag);
                }
                frameQueue.add(new Frame(speech, tag, null, null));
                return;
            }

            String text = speech.getText();
            if (StringUtils.hasText(text)) {
                flushPreviousSentence(pendingText, tag);
            } else {
                text = pendingText.getAndSet(null);
            }

            List<OpusProcessor.EncodedFrame> encoded = opusProcessor.pcmToOpus(speech.getOutput(), true);
            if (!CollectionUtils.isEmpty(encoded)) {
                if (StringUtils.hasText(text)) {
                    pendingText.set(null);
                }
                frameQueue.addAll(toFrames(encoded, tag, text));
            } else if (StringUtils.hasText(text)) {
                pendingText.set(text);
            }
        }
    }

    private void onStreamError(Throwable error, int myGeneration, AtomicBoolean produced,
                               CompletableFuture<PlaybackResult> finished) {
        log.error("合成的语音流出错 - SessionId: {}", session.getSessionId(), error);
        synchronized (encodeLock) {
            if (myGeneration != generation.get()) {
                return;
            }
            finishPlayback(produced.get(), finished);
        }
        subscribeNext();
    }

    private void onStreamComplete(int myGeneration, ReplyTag tag, AtomicBoolean produced,
                                  AtomicReference<String> pendingText, CompletableFuture<PlaybackResult> finished) {
        synchronized (encodeLock) {
            if (myGeneration != generation.get()) {
                return;
            }
            List<OpusProcessor.EncodedFrame> encoded = opusProcessor.flushLeftover();
            if (!CollectionUtils.isEmpty(encoded)) {
                frameQueue.addAll(toFrames(encoded, tag, pendingText.getAndSet(null)));
            }
            finishPlayback(produced.get(), finished);
            frameQueue.add(SENTENCE_GAP_MARKER);
        }
        subscribeNext();
    }

    private void finishPlayback(boolean produced, CompletableFuture<PlaybackResult> finished) {
        if (produced) {
            frameQueue.add(Frame.endOf(finished));
        } else {
            settle(finished, PlaybackResult.FAILED);
        }
    }

    /** 新句开始前冲出编码器中上一句不足一帧的残留样本，避免串帧与字幕提前 */
    private void flushPreviousSentence(AtomicReference<String> pendingText, ReplyTag tag) {
        List<OpusProcessor.EncodedFrame> tail = opusProcessor.flushLeftover();
        if (!CollectionUtils.isEmpty(tail)) {
            frameQueue.addAll(toFrames(tail, tag, pendingText.getAndSet(null)));
        }
    }

    private List<Frame> toFrames(List<OpusProcessor.EncodedFrame> encoded, ReplyTag tag, String text) {
        boolean keepPcm = needsReferencePcm();
        List<Frame> out = new ArrayList<>(encoded.size());
        for (int i = 0; i < encoded.size(); i++) {
            OpusProcessor.EncodedFrame frame = encoded.get(i);
            Speech speech = i == 0 && StringUtils.hasText(text)
                    ? new Speech(frame.opus(), text)
                    : new Speech(frame.opus());
            out.add(new Frame(speech, tag, keepPcm ? frame.pcm() : null, null));
        }
        return out;
    }

    private void subscribeNext() {
        synchronized (fluxDisposable) {
            QueuedFlux next = fluxQueue.poll();
            if (next != null) {
                subscribe(next.flux(), next.tag(), next.finished());
            } else {
                fluxDisposable.set(null);
            }
        }
    }

    private void sendFramesLoop() {
        int myGeneration = generation.get();
        try {
            runSendLoop(myGeneration);
        } catch (RuntimeException e) {
            log.warn("音频发送线程异常退出 - SessionId: {}", session.getSessionId(), e);
            synchronized (fluxDisposable) {
                if (generation.get() == myGeneration) {
                    running = false;
                    setPlaying(false);
                    resetTimeline();
                    settleAll(PlaybackResult.STOPPED);
                }
            }
        }
    }

    private void runSendLoop(int myGeneration) {
        while (running && generation.get() == myGeneration) {
            if (paused) {
                if (!handlePaused(myGeneration)) {
                    break;
                }
                continue;
            }

            Frame frame = frameQueue.peek();
            if (frame != null && frame.finished() != null) {
                frameQueue.poll();
                settle(frame.finished(), PlaybackResult.COMPLETED);
                continue;
            }
            if (frame == SENTENCE_GAP_MARKER) {
                frameQueue.poll();
                addSentenceGap();
                continue;
            }
            if (gapFramesRemaining > 0) {
                if (nothingMoreToPlay()) {
                    clearSentenceGap();
                    continue;
                }
                if (!sendSilenceTick()) {
                    break;
                }
                consumeGapFrame();
                continue;
            }
            if (frame != null) {
                frameQueue.poll();
                sendSpeech(frame, myGeneration);
                continue;
            }
            if (!handleIdle(myGeneration)) {
                break;
            }
        }
    }

    private boolean handlePaused(int myGeneration) {
        if (!isPlaying()) {
            return awaitResume(myGeneration);
        }
        if (resumeIfExpired()) {
            return true;
        }
        return sendSilenceTick();
    }

    private boolean handleIdle(int myGeneration) {
        if (fluxDisposable.get() == null && !isToolCalling()) {
            if (!sleepMillis(STOP_DRAIN_WAIT_MS)) {
                return false;
            }
            if (finishIfDrained(myGeneration)) {
                sendStop();
                return false;
            }
            return true;
        }
        return isPlaying() ? sendSilenceTick() : sleepMillis(10);
    }

    private boolean nothingMoreToPlay() {
        return frameQueue.isEmpty() && fluxDisposable.get() == null && !isToolCalling();
    }

    /** 在订阅生命周期锁下核对排空并停线程，防止新 play() 读到旧 running 而漏起线程 */
    private boolean finishIfDrained(int myGeneration) {
        synchronized (fluxDisposable) {
            if (generation.get() != myGeneration || !nothingMoreToPlay()) {
                return false;
            }
            running = false;
            resetTimeline();
            return true;
        }
    }

    private void settle(CompletableFuture<PlaybackResult> finished, PlaybackResult result) {
        unfinished.remove(finished);
        finished.complete(result);
    }

    private void settleAll(PlaybackResult result) {
        for (CompletableFuture<PlaybackResult> finished : List.copyOf(unfinished)) {
            settle(finished, result);
        }
    }

    private void resetTimeline() {
        startTimestamp = 0;
        playPosition = BURST_OFFSET_NS;
    }

    private void addSentenceGap() {
        pauseLock.lock();
        try {
            gapFramesRemaining += DEFAULT_GAP_FRAMES;
        } finally {
            pauseLock.unlock();
        }
    }

    private void clearSentenceGap() {
        pauseLock.lock();
        try {
            gapFramesRemaining = 0;
        } finally {
            pauseLock.unlock();
        }
    }

    private void consumeGapFrame() {
        pauseLock.lock();
        try {
            if (gapFramesRemaining > 0) {
                gapFramesRemaining--;
            }
        } finally {
            pauseLock.unlock();
        }
    }

    private boolean awaitResume(int myGeneration) {
        pauseLock.lock();
        try {
            while (paused && running && generation.get() == myGeneration) {
                long remainingNs = pauseDeadlineNs - System.nanoTime();
                if (remainingNs <= 0) {
                    resumeOnTimeout();
                    break;
                }
                try {
                    pauseResumed.awaitNanos(remainingNs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        } finally {
            pauseLock.unlock();
        }
        return running && generation.get() == myGeneration;
    }

    private boolean resumeIfExpired() {
        pauseLock.lock();
        try {
            if (!paused || System.nanoTime() < pauseDeadlineNs) {
                return false;
            }
            resumeOnTimeout();
            return true;
        } finally {
            pauseLock.unlock();
        }
    }

    @Override
    public void pause(long maxMillis) {
        pauseLock.lock();
        try {
            if (!paused) {
                pauseStartNs = System.nanoTime();
            }
            paused = true;
            pauseDeadlineNs = System.nanoTime() + maxMillis * 1_000_000L;
        } finally {
            pauseLock.unlock();
        }
    }

    @Override
    public void resume() {
        pauseLock.lock();
        try {
            if (paused) {
                doResume();
            }
        } finally {
            pauseLock.unlock();
        }
    }

    /** 调用方须持有 pauseLock */
    private void resumeOnTimeout() {
        log.info("暂停超时，自动续播 - SessionId: {}", session.getSessionId());
        doResume();
    }

    /** 调用方须持有 pauseLock */
    private void doResume() {
        paused = false;
        log.debug("续播，已暂停 {}ms - SessionId: {}", (System.nanoTime() - pauseStartNs) / 1_000_000L,
                session.getSessionId());
        gapFramesRemaining = 0;
        while (frameQueue.peek() == SENTENCE_GAP_MARKER) {
            frameQueue.poll();
        }
        pauseResumed.signalAll();
    }

    @Override
    public boolean isPaused() {
        return paused;
    }

    private boolean waitForSlot() {
        long now = System.nanoTime();
        long delay = startTimestamp + playPosition - now;
        if (delay < -MAX_LAG_NS) {
            if (now - lastLagLogNs > LAG_LOG_INTERVAL_NS) {
                log.warn("发送线程失步，落后{}ms，重锚定时间轴 - SessionId: {}",
                        -delay / 1_000_000L, session.getSessionId());
                lastLagLogNs = now;
            }
            startTimestamp = now - playPosition;
            delay = 0;
        }
        return delay <= 0 || sleepNanos(delay);
    }

    private boolean sendSilenceTick() {
        if (!waitForSlot()) {
            return false;
        }
        sendSilenceFrame();
        playPosition += FRAME_INTERVAL_NS;
        return true;
    }

    private void sendSpeech(Frame queued, int myGeneration) {
        Speech speech = queued.speech();
        if (!isPlaying()) {
            sendStart();
        }
        if (startTimestamp == 0) {
            startTimestamp = System.nanoTime();
        }
        if (!waitForSlot() || requeueIfPaused(queued, myGeneration)) {
            return;
        }

        session.setLastActivityTime(DateUtils.instant());
        String text = speech.getText();
        if (StringUtils.hasText(text)) {
            String mood = speech.getMood();
            sendEmotion(StringUtils.hasText(mood) ? mood : SpeechText.getRandomEmotion());
            sendSentenceStart(text, queued.tag() != null);
        }
        sendOpusFrame(speech.getOutput(), queued.referencePcm(), queued.tag());
        playPosition += FRAME_INTERVAL_NS;
    }

    private boolean requeueIfPaused(Frame queued, int myGeneration) {
        pauseLock.lock();
        try {
            if (generation.get() != myGeneration) {
                return true;
            }
            if (paused) {
                frameQueue.addFirst(queued);
                return true;
            }
            return false;
        } finally {
            pauseLock.unlock();
        }
    }

    private static boolean sleepMillis(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean sleepNanos(long nanos) {
        try {
            Thread.sleep(nanos / 1_000_000L, (int) (nanos % 1_000_000L));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void stop() {
        super.stop();
        synchronized (fluxDisposable) {
            running = false;
            synchronized (encodeLock) {
                generation.incrementAndGet();
                Thread thread = senderThread;
                if (thread != null && thread != Thread.currentThread()) {
                    thread.interrupt();
                }
                pauseLock.lock();
                try {
                    paused = false;
                    gapFramesRemaining = 0;
                    fluxQueue.clear();
                    frameQueue.clear();
                    pauseResumed.signalAll();
                } finally {
                    pauseLock.unlock();
                }
                Disposable disposable = fluxDisposable.getAndSet(null);
                if (disposable != null && !disposable.isDisposed()) {
                    disposable.dispose();
                }
                opusProcessor.discardLeftover();
                settleAll(PlaybackResult.STOPPED);
            }
            resetTimeline();
        }
        if (getOpusRecorder() != null) {
            getOpusRecorder().closeOpusFile();
        }
    }

    @Override
    public boolean hasContent() {
        return isPlaying() || !fluxQueue.isEmpty() || !frameQueue.isEmpty() || fluxDisposable.get() != null;
    }

    @Override
    public boolean isDrained() {
        return fluxQueue.isEmpty() && frameQueue.isEmpty() && fluxDisposable.get() == null;
    }
}
