package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.OpusProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ScheduledPlayer 时序不变量：暂停续播/静音填充、PCM 句边界冲尾与代次隔离、录音收尾与参考 PCM */
class ScheduledPlayerTest {

    private static final int FRAME_SAMPLES = AudioUtils.FRAME_SIZE;
    private static final int SENTENCE_GAP_FRAMES = 4;

    private MessageSender sender;
    private ScheduledPlayer player;
    private final List<Boolean> sentFrames = Collections.synchronizedList(new ArrayList<>());
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());

    @BeforeEach
    void setUp() {
        sender = mock(MessageSender.class);
        doAnswer(inv -> {
            byte[] frame = inv.getArgument(1);
            boolean real = !Arrays.equals(frame, OpusProcessor.silenceFrame());
            sentFrames.add(real);
            events.add(real ? "frame" : "silence");
            return null;
        }).when(sender).sendBinaryMessage(any(), any(), anyLong());
        doAnswer(inv -> {
            if ("sentence_start".equals(inv.getArgument(2))) {
                events.add("text:" + inv.<String>getArgument(1));
            }
            return null;
        }).when(sender).sendTtsMessage(any(), any(), any());
        WebSocketSession springSession =
                mock(WebSocketSession.class);
        lenient().when(springSession.getId()).thenReturn("s1");
        player = new ScheduledPlayer(new WebSocketChatSession(springSession), sender);
    }

    @AfterEach
    void tearDown() {
        player.stop();
    }

    @Test
    void pauseResumeAutoDeadlineStopReleaseAndGapSilenceWork() {
        // 超期自动续播
        player.pause(200);
        player.play(Flux.fromIterable(speeches(3, "自动。")), new TestReplyTag());
        awaitUntil(() -> realFrames() >= 3);
        assertThat(player.isPaused()).isFalse();
        verify(sender, timeout(5000)).sendTtsMessage(any(), isNull(), eq("stop"));

        // 播放中暂停补静音并保序续播
        sentFrames.clear();
        Sinks.Many<Speech> sink = Sinks.many().unicast().onBackpressureBuffer();
        player.play(sink.asFlux(), new TestReplyTag());
        emit(sink, speeches(2, "第一句。"));
        awaitUntil(() -> realFrames() >= 2);
        player.pause(5000);
        int silStart = silenceFrames();
        awaitUntil(() -> silenceFrames() > silStart);
        int heldReal = realFrames();
        emit(sink, speeches(3, null));
        awaitUntil(() -> silenceFrames() >= silStart + SENTENCE_GAP_FRAMES);
        assertThat(realFrames()).isEqualTo(heldReal);
        assertThat(player.hasContent()).isTrue();
        player.resume();
        awaitUntil(() -> realFrames() >= 5);
        sink.tryEmitComplete();
        verify(sender, timeout(5000).times(2)).sendTtsMessage(any(), isNull(), eq("stop"));

        // 暂停中 stop 释放发送线程
        player.pause(5000);
        player.play(Flux.fromIterable(speeches(2, "取消。")), new TestReplyTag());
        Thread senderThread = (Thread) ReflectionTestUtils.getField(player, "senderThread");
        assertThat(senderThread).isNotNull();
        player.stop();
        awaitUntil(() -> !senderThread.isAlive());
        assertThat(player.isPaused()).isFalse();

        // 句间静音、末句不补尾静音、上游断流补静音
        sentFrames.clear();
        Sinks.Many<Speech> first = Sinks.many().unicast().onBackpressureBuffer();
        Sinks.Many<Speech> second = Sinks.many().unicast().onBackpressureBuffer();
        TestReplyTag tag = new TestReplyTag();
        player.play(first.asFlux(), tag);
        player.play(second.asFlux(), tag);
        emit(first, speeches(3, "第一句。"));
        first.tryEmitComplete();
        emit(second, speeches(2, "第二句。"));
        awaitUntil(() -> silenceAfterReal(frameTimeline(), 5) >= 2);
        emit(second, speeches(2, null));
        second.tryEmitComplete();
        verify(sender, timeout(5000).times(3)).sendTtsMessage(any(), isNull(), eq("stop"));

        List<Boolean> timeline = frameTimeline();
        assertThat(realFrames()).isEqualTo(7);
        assertThat(silenceAfterReal(timeline, 3)).isGreaterThanOrEqualTo(SENTENCE_GAP_FRAMES);
        assertThat(silenceAfterReal(timeline, 5)).isGreaterThanOrEqualTo(2);
        assertThat(timeline.getLast()).isTrue();
    }

    @Test
    void pcmSentenceBoundariesGenerationIsolationAndEncoderLeftoverCleanupWork() throws Exception {
        player.play(Flux.just(
                new Speech(pcm(FRAME_SAMPLES + FRAME_SAMPLES / 2), "第一句。"),
                new Speech(pcm(FRAME_SAMPLES / 2), "短句。"),
                Speech.ofOpus(new byte[]{1, 2, 3}, "缓存句。"),
                new Speech(pcm(FRAME_SAMPLES / 2), "末句。")), new TestReplyTag());
        verify(sender, timeout(5000)).sendTtsMessage(any(), isNull(), eq("stop"));
        assertThat(audioTimeline()).containsExactly(
                "text:第一句。", "frame", "frame", "text:短句。", "frame", "text:缓存句。", "frame", "text:末句。", "frame");

        events.clear();
        OpusProcessor encoder = (OpusProcessor) ReflectionTestUtils.getField(player, "opusProcessor");
        OpusProcessor.LeftoverState state =
                (OpusProcessor.LeftoverState) ReflectionTestUtils.getField(encoder, "leftoverStates");
        LateCallbackPublisher upstream = new LateCallbackPublisher();
        player.play(Flux.from(upstream), new TestReplyTag());
        assertThat(upstream.awaitSubscribed()).isTrue();
        upstream.emit(new Speech(pcm(FRAME_SAMPLES + FRAME_SAMPLES / 2), "在途。"));
        awaitUntil(() -> events.contains("frame"));
        assertThat(state.leftoverCount).isPositive();

        player.stop();
        assertThat(state.leftoverCount).isZero();
        events.clear();
        upstream.emit(new Speech(pcm(FRAME_SAMPLES), "上一轮残句。"));
        assertThat(player.isDrained()).isTrue();
        assertThat(events).isEmpty();
    }

    @Test
    void recorderCallbacksReferencePcmAndInterruptCloseWork() throws Exception {
        OpusRecorder recorder = mock(OpusRecorder.class);
        player.setOpusRecorder(recorder);

        TestReplyTag tag = new TestReplyTag();
        player.play(Flux.just(Speech.ofOpus(new byte[]{1}, "一句话。"), Speech.ofOpus(new byte[]{2})), tag);
        verify(recorder, timeout(5000)).onSendStop();
        InOrder order = inOrder(recorder);
        order.verify(recorder, times(2)).onSendReplyFrame(any(), any(), anyLong(), eq(tag));
        order.verify(recorder).onSendStop();

        player.play(Flux.just(Speech.ofOpus(new byte[]{1}, "非回复。"), Speech.ofOpus(new byte[]{2})), null);
        verify(recorder, timeout(5000).times(2)).onSendUnrecordedFrame(any(), any(), anyLong());

        when(recorder.needsReferencePcm()).thenReturn(true);
        byte[] samples = pcm(FRAME_SAMPLES);
        player.play(Flux.just(new Speech(samples, "有AEC。")), tag);
        ArgumentCaptor<byte[]> ref = ArgumentCaptor.forClass(byte[].class);
        verify(recorder, timeout(5000).times(3)).onSendReplyFrame(any(), ref.capture(), anyLong(), eq(tag));
        assertThat(ref.getValue()).isEqualTo(samples);

        when(recorder.needsReferencePcm()).thenReturn(false);
        player.play(Flux.just(new Speech(samples, "无AEC。")), tag);
        verify(recorder, timeout(5000).times(4)).onSendReplyFrame(any(), ref.capture(), anyLong(), eq(tag));
        assertThat(ref.getValue()).isNull();

        player.stop();
        verify(recorder).closeOpusFile();
        verify(sender, never()).sendTtsMessage(any(), eq("上一轮残句。"), eq("sentence_start"));

        // PlaybackResult 结算：帧发完 COMPLETED、空流 FAILED、中途出错已出帧 COMPLETED、stop/发送异常 STOPPED
        player.setOpusRecorder(null);
        sentFrames.clear();
        CompletableFuture<Integer> atComplete = player.play(Flux.fromIterable(speeches(3, "完成。"))).thenApply(r -> {
            assertThat(r).isEqualTo(PlaybackResult.COMPLETED);
            return realFrames();
        });
        assertThat(atComplete.get(5, TimeUnit.SECONDS)).isEqualTo(3);
        assertThat(player.play(Flux.empty()).get(5, TimeUnit.SECONDS)).isEqualTo(PlaybackResult.FAILED);
        assertThat(player.play(Flux.concat(Flux.fromIterable(speeches(2, "半途。")), Flux.error(new IllegalStateException("断流"))))
                .get(5, TimeUnit.SECONDS)).isEqualTo(PlaybackResult.COMPLETED);

        CompletableFuture<PlaybackResult> playing = player.play(Flux.concat(Flux.fromIterable(speeches(1, "在播。")), Flux.never()));
        CompletableFuture<PlaybackResult> queued = player.play(Flux.fromIterable(speeches(1, "排队。")));
        player.stop();
        assertThat(playing.get(2, TimeUnit.SECONDS)).isEqualTo(PlaybackResult.STOPPED);
        assertThat(queued.get(2, TimeUnit.SECONDS)).isEqualTo(PlaybackResult.STOPPED);

        doThrow(new IllegalStateException("连接已断")).when(sender).sendBinaryMessage(any(), any(), anyLong());
        assertThat(player.play(Flux.fromIterable(speeches(2, "断连。"))).get(5, TimeUnit.SECONDS))
                .isEqualTo(PlaybackResult.STOPPED);
    }

    private static List<Speech> speeches(int count, String text) {
        List<Speech> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(i == 0 && text != null ? Speech.ofOpus(new byte[]{(byte) i}, text) : Speech.ofOpus(new byte[]{(byte) i}));
        }
        return list;
    }

    private static void emit(Sinks.Many<Speech> sink, List<Speech> items) {
        items.forEach(s -> sink.emitNext(s, Sinks.EmitFailureHandler.busyLooping(Duration.ofSeconds(1))));
    }

    private int realFrames() { return (int) frameTimeline().stream().filter(b -> b).count(); }
    private int silenceFrames() { return (int) frameTimeline().stream().filter(b -> !b).count(); }
    private List<Boolean> frameTimeline() { synchronized (sentFrames) { return List.copyOf(sentFrames); } }
    private List<String> audioTimeline() { synchronized (events) { return events.stream().filter(e -> !"silence".equals(e)).toList(); } }

    private static int silenceAfterReal(List<Boolean> timeline, int nth) {
        int real = 0, silence = 0;
        for (boolean isReal : timeline) {
            if (isReal) { if (++real > nth) break; }
            else if (real == nth) silence++;
        }
        return silence;
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(2).toNanos());
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static byte[] pcm(int samples) {
        byte[] buf = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short v = (short) (8000 * Math.sin(2 * Math.PI * 440 * i / AudioUtils.SAMPLE_RATE));
            buf[i * 2] = (byte) (v & 0xFF);
            buf[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return buf;
    }

    private static final class LateCallbackPublisher implements Publisher<Speech> {
        private final AtomicReference<Subscriber<? super Speech>> sub = new AtomicReference<>();
        private final CountDownLatch subscribed = new CountDownLatch(1);
        @Override public void subscribe(Subscriber<? super Speech> downstream) {
            sub.set(downstream);
            downstream.onSubscribe(new Subscription() { @Override public void request(long n) {} @Override public void cancel() {} });
            subscribed.countDown();
        }
        boolean awaitSubscribed() throws InterruptedException { return subscribed.await(5, TimeUnit.SECONDS); }
        void emit(Speech speech) { sub.get().onNext(speech); }
    }
}
