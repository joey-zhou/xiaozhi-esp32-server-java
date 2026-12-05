package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MessageBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.message.service.MessageService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.OpusProcessor;
import org.gagravarr.opus.OpusAudioData;
import org.gagravarr.opus.OpusFile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Opus 录音单测：granule 累加、非回复/静音不落盘、同轮续写与换轮切文件、写库不查会话、残帧防护与并发关闭完整性。 */
class OpusRecorderTest {

    private static final byte[] PCM = new byte[AudioUtils.FRAME_SIZE * 2];

    @TempDir
    private Path tempDir;

    private ChatSession session;
    private AecService aecService;
    private MessageService messageService;
    private OpusRecorder recorder;
    private final RuntimePathConfig runtimePathConfig = new RuntimePathConfig();

    @BeforeEach
    void setUp() {
        session = mock(ChatSession.class);
        aecService = mock(AecService.class);
        messageService = mock(MessageService.class);
        DeviceBO device = new DeviceBO();
        device.setDeviceId("dev-1");
        device.setRoleId(1);
        when(session.getDevice()).thenReturn(device);
        runtimePathConfig.setDataDir(tempDir.toString());
        recorder = new OpusRecorder(session, messageService, aecService, mock(StorageServiceFactory.class),
                runtimePathConfig);
    }

    @Test
    @DisplayName("回复帧按序累加 granule，非回复与静音帧只喂 AEC 不写录音")
    void granuleAccumulatesWhileUnrecordedAndSilenceOnlyFeedAec() throws IOException {
        TestReplyTag tag = new TestReplyTag(Instant.ofEpochMilli(1_700_000_000_000L)).finish();
        List<byte[]> frames = opusFrames(3);
        byte[] silence = OpusProcessor.silenceFrame();

        recorder.onSendUnrecordedFrame(frames.get(0), PCM, 900L);
        frames.forEach(frame -> recorder.onSendReplyFrame(frame, PCM, 1000L, tag));
        recorder.onSendSilenceFrame(silence, 1060L);
        recorder.onSendStop();

        long samples = new OpusAudioData(frames.getFirst()).getNumberOfSamples();
        assertThat(granulePositions(audioPath(tag))).containsExactly(samples, samples * 2, samples * 3);
        verify(aecService, times(5)).feedReference(any(), any(), any(), anyLong());
        verify(aecService).feedReference(any(), eq(silence), eq(OpusProcessor.silencePcm()), eq(1060L));
    }

    @Test
    @DisplayName("同轮中途停播或插播非回复帧续写同文件，换新一轮切文件并重置 granule")
    void midReplyStopContinuesFileAndNewReplyRotatesFile() throws IOException {
        TestReplyTag first = new TestReplyTag(Instant.ofEpochMilli(1_700_000_002_000L));
        List<byte[]> frames = opusFrames(3);

        recorder.onSendReplyFrame(frames.get(0), PCM, 1000L, first);
        recorder.onSendUnrecordedFrame(frames.get(0), PCM, 1060L);
        recorder.onSendStop();
        recorder.onSendReplyFrame(frames.get(1), PCM, 2000L, first);

        TestReplyTag second = new TestReplyTag(Instant.ofEpochMilli(1_700_000_003_000L)).finish();
        recorder.onSendReplyFrame(frames.get(0), PCM, 3000L, second);
        recorder.onSendReplyFrame(frames.get(2), PCM, 3060L, second);
        recorder.onSendStop();

        long samples = new OpusAudioData(frames.getFirst()).getNumberOfSamples();
        assertThat(granulePositions(audioPath(first))).containsExactly(samples, samples * 2);
        assertThat(granulePositions(audioPath(second))).containsExactly(samples, samples * 2);
    }

    @Test
    @DisplayName("首 token 前不建文件，写库走标签不查 Persona，打断残帧不覆盖原录音")
    void tagLinkageAndLateFrameGuard() throws IOException {
        recorder.closeOpusFile();
        recorder.onSendReplyFrame(opusFrames(1).getFirst(), PCM, 1000L, new TestReplyTag(null));
        recorder.onSendStop();
        verify(session, never()).getDevice();
        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }

        // 写库按标签不回查 Persona
        TestReplyTag tagged = new TestReplyTag(Instant.ofEpochMilli(1_700_000_009_000L)).finish();
        List<byte[]> frames = opusFrames(4);
        recorder.onSendReplyFrame(frames.get(0), PCM, 1000L, tagged);
        recorder.onSendStop();
        verify(messageService, timeout(2000)).updateAssistantAudio(eq("dev-1"), eq(1), any(), any(), any());
        verify(session, never()).getPersona();

        // 打断收尾后同标签残帧不覆盖原录音，下一轮照常录
        TestReplyTag aborted = new TestReplyTag(Instant.ofEpochMilli(1_700_000_004_000L));
        frames.subList(0, 3).forEach(f -> recorder.onSendReplyFrame(f, PCM, 1000L, aborted));
        recorder.closeOpusFile();
        recorder.onSendReplyFrame(frames.get(3), PCM, 1180L, aborted);
        assertThat(granulePositions(audioPath(aborted))).hasSize(3);

        TestReplyTag next = new TestReplyTag(Instant.ofEpochMilli(1_700_000_005_000L)).finish();
        recorder.onSendReplyFrame(frames.get(0), PCM, 2000L, next);
        recorder.onSendStop();
        assertThat(granulePositions(audioPath(next))).hasSize(1);
    }

    @Test
    @DisplayName("并发发帧与反复收尾下每个落盘文件均完整可读、granule 连续")
    void concurrentSendAndCloseKeepsRecordingsIntact() throws Exception {
        byte[] frame = opusFrames(1).getFirst();
        long samplesPerFrame = new OpusAudioData(frame).getNumberOfSamples();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> senderError = new AtomicReference<>();
        AtomicReference<TestReplyTag> current = new AtomicReference<>(
                new TestReplyTag(Instant.ofEpochMilli(1_700_000_999_000L)));
        AtomicInteger writtenForTag = new AtomicInteger();

        Thread sender = Thread.ofPlatform().start(() -> {
            try {
                while (running.get()) {
                    recorder.onSendReplyFrame(frame, PCM, 1000L, current.get());
                    writtenForTag.incrementAndGet();
                }
            } catch (Throwable t) {
                senderError.set(t);
            }
        });

        List<TestReplyTag> recorded = new ArrayList<>();
        try {
            for (int i = 0; i < 80; i++) {
                TestReplyTag tag = new TestReplyTag(Instant.ofEpochMilli(1_700_001_000_000L + i * 1000L));
                writtenForTag.set(0);
                current.set(tag);
                recorded.add(tag);
                awaitUntil(() -> writtenForTag.get() > 0);
                recorder.closeOpusFile();
            }
        } finally {
            running.set(false);
            sender.join(5000);
        }
        recorder.closeOpusFile();

        assertThat(senderError.get()).isNull();
        for (TestReplyTag tag : recorded) {
            Path path = audioPath(tag);
            if (!Files.exists(path)) {
                continue;
            }
            List<Long> positions = granulePositions(path);
            for (int i = 0; i < positions.size(); i++) {
                assertThat(positions.get(i)).isEqualTo(samplesPerFrame * (i + 1));
            }
        }
    }

    private Path audioPath(ReplyTag tag) {
        return runtimePathConfig.resolveStorageKey(runtimePathConfig.recordingKey(
                "dev-1", 1, MessageBO.SENDER_ASSISTANT, tag.assistantMessageCreatedAt()));
    }

    private static List<Long> granulePositions(Path path) throws IOException {
        assertThat(path).exists();
        List<Long> positions = new ArrayList<>();
        try (OpusFile file = new OpusFile(path.toFile())) {
            OpusAudioData data;
            while ((data = file.getNextAudioPacket()) != null) {
                positions.add(data.getGranulePosition());
            }
        }
        return positions;
    }

    private static void awaitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            LockSupport.parkNanos(Duration.ofMillis(1).toNanos());
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static List<byte[]> opusFrames(int count) {
        int samples = AudioUtils.FRAME_SIZE * count;
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short value = (short) (8000 * Math.sin(2 * Math.PI * 440 * i / AudioUtils.SAMPLE_RATE));
            pcm[i * 2] = (byte) (value & 0xFF);
            pcm[i * 2 + 1] = (byte) ((value >> 8) & 0xFF);
        }
        List<byte[]> frames = new OpusProcessor().pcmToOpus(pcm, false).stream()
                .map(OpusProcessor.EncodedFrame::opus)
                .toList();
        assertThat(frames).hasSize(count);
        return frames;
    }
}
