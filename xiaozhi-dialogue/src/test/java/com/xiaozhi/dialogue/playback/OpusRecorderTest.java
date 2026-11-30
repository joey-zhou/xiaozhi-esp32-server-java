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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI 回复录音落盘的
 * granule position 必须逐帧累加写入，恒为 0 会被符合规范的解码器（ffmpeg / 浏览器）
 * 按 end-trim 裁成 0 时长；句间与暂停下发的静音帧只喂 AEC，写进录音会把每条回复撑长。
 */
class OpusRecorderTest {

    @TempDir
    private Path tempDir;

    private ChatSession session;
    private AecService aecService;
    private OpusRecorder recorder;
    private final RuntimePathConfig runtimePathConfig = new RuntimePathConfig();

    @BeforeEach
    void setUp() {
        session = mock(ChatSession.class);
        aecService = mock(AecService.class);
        DeviceBO device = new DeviceBO();
        device.setDeviceId("dev-1");
        device.setRoleId(1);
        when(session.getDevice()).thenReturn(device);
        runtimePathConfig.setDataDir(tempDir.toString());
        recorder = new OpusRecorder(session, mock(MessageService.class), aecService, mock(StorageServiceFactory.class),
                runtimePathConfig);
    }

    @Test
    void granulePositionAccumulatesAcrossFrames() throws IOException {
        Instant createdAt = Instant.ofEpochMilli(1_700_000_000_000L);
        recorder.setAssistantMessageCreatedAt(createdAt);
        List<byte[]> frames = opusFrames(3);

        frames.forEach(frame -> recorder.onSendOpusFrame(frame, PCM, 1000L));
        recorder.onSendStop();

        long samplesPerFrame = new OpusAudioData(frames.get(0)).getNumberOfSamples();
        assertThat(samplesPerFrame).isPositive();
        assertThat(granulePositions(audioPath(createdAt)))
                .containsExactly(samplesPerFrame, samplesPerFrame * 2, samplesPerFrame * 3);
    }

    @Test
    void framesOutsideAnyReplyAreFedToAecButNotRecorded() throws IOException {
        // 上一轮回复留下的关联还在：问候、故障提示这类帧写进来就成了那条助手消息录音的一部分
        Instant createdAt = Instant.ofEpochMilli(1_700_000_002_000L);
        recorder.setAssistantMessageCreatedAt(createdAt);
        List<byte[]> frames = opusFrames(2);

        recorder.onSendUnrecordedFrame(frames.get(0), PCM, 1000L);
        recorder.onSendUnrecordedFrame(frames.get(1), PCM, 1060L);
        recorder.onSendStop();

        verify(aecService, times(2)).feedReference(any(), any(), any(), anyLong());
        assertThat(audioPath(createdAt)).doesNotExist();
    }

    @Test
    void silenceFramesAreFedToAecButNotRecorded() throws IOException {
        Instant createdAt = Instant.ofEpochMilli(1_700_000_001_000L);
        recorder.setAssistantMessageCreatedAt(createdAt);
        byte[] silence = OpusProcessor.silenceFrame();

        recorder.onSendOpusFrame(opusFrames(1).get(0), PCM, 1000L);
        recorder.onSendSilenceFrame(silence, 1060L);
        recorder.onSendSilenceFrame(silence, 1120L);
        recorder.onSendStop();

        // 三帧都作为 AEC 参考出让，只有真帧写进录音
        verify(aecService, times(3)).feedReference(any(), any(), any(), anyLong());
        // 静音帧的参考信号是常量 PCM，不走解码
        verify(aecService).feedReference(any(), eq(silence), eq(OpusProcessor.silencePcm()), eq(1060L));
        assertThat(granulePositions(audioPath(createdAt))).hasSize(1);
    }

    @Test
    void newStartClosesPreviousFileAndRestartsGranule() throws IOException {
        Instant first = Instant.ofEpochMilli(1_700_000_002_000L);
        recorder.setAssistantMessageCreatedAt(first);
        recorder.onSendOpusFrame(opusFrames(1).get(0), PCM, 1000L);

        // 上一条回复的文件没关就来了新一轮，必须先收尾再开新文件
        Instant second = Instant.ofEpochMilli(1_700_000_003_000L);
        recorder.setAssistantMessageCreatedAt(second);
        recorder.onSendStart();
        List<byte[]> frames = opusFrames(2);
        frames.forEach(frame -> recorder.onSendOpusFrame(frame, PCM, 2000L));
        recorder.onSendStop();

        long samplesPerFrame = new OpusAudioData(frames.get(0)).getNumberOfSamples();
        assertThat(granulePositions(audioPath(first))).containsExactly(samplesPerFrame);
        assertThat(granulePositions(audioPath(second)))
                .containsExactly(samplesPerFrame, samplesPerFrame * 2);
    }

    @Test
    void noFileCreatedWithoutAssistantTimestamp() throws IOException {
        // 问候语、告别语没有对应的 assistant 消息，不建文件但仍要喂 AEC
        recorder.onSendOpusFrame(opusFrames(1).get(0), PCM, 1000L);
        recorder.onSendStop();

        verify(session, never()).getDevice();
        verify(aecService).feedReference(any(), any(), any(), anyLong());
        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void closeWithoutOpenFileIsNoOp() throws IOException {
        recorder.closeOpusFile();
        recorder.closeOpusFile();

        try (Stream<Path> files = Files.list(tempDir)) {
            assertThat(files).isEmpty();
        }
    }

    /**
     * 打断时收尾在识别回调线程，播放线程可能已经进了发帧、稍后还会落下一帧。
     * 这一帧不能为同一条消息重开文件：同一路径会被截成一帧的残片，再以残片更新消息音频
     */
    @Test
    void lateFrameAfterAbortDoesNotOverwriteRecording() throws IOException {
        Instant createdAt = Instant.ofEpochMilli(1_700_000_004_000L);
        recorder.setAssistantMessageCreatedAt(createdAt);
        List<byte[]> frames = opusFrames(4);
        frames.subList(0, 3).forEach(frame -> recorder.onSendOpusFrame(frame, PCM, 1000L));

        recorder.closeOpusFile();
        recorder.onSendOpusFrame(frames.get(3), PCM, 1180L);

        assertThat(granulePositions(audioPath(createdAt))).hasSize(3);
        // 下一条消息照常录
        Instant next = Instant.ofEpochMilli(1_700_000_005_000L);
        recorder.setAssistantMessageCreatedAt(next);
        recorder.onSendOpusFrame(frames.get(0), PCM, 2000L);
        recorder.onSendStop();
        assertThat(granulePositions(audioPath(next))).hasSize(1);
    }

    /** 播放线程不停发帧、另一线程反复收尾，每个落盘的录音都必须完整可读、帧序连续 */
    @Test
    void closingWhileFramesAreSentKeepsEveryRecordingIntact() throws Exception {
        byte[] frame = opusFrames(1).get(0);
        long samplesPerFrame = new OpusAudioData(frame).getNumberOfSamples();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<Throwable> senderError = new AtomicReference<>();
        Thread sender = Thread.ofPlatform().start(() -> {
            try {
                while (running.get()) {
                    recorder.onSendOpusFrame(frame, PCM, 1000L);
                }
            } catch (Throwable t) {
                senderError.set(t);
            }
        });
        List<Instant> recorded = new ArrayList<>();
        try {
            for (int i = 0; i < 200; i++) {
                // 录音按秒命名，每条消息错开一秒
                Instant createdAt = Instant.ofEpochMilli(1_700_001_000_000L + i * 1000L);
                recorder.setAssistantMessageCreatedAt(createdAt);
                recorded.add(createdAt);
                Thread.sleep(1);
                recorder.closeOpusFile();
            }
        } finally {
            running.set(false);
            sender.join();
        }
        // 最后一次收尾可能摘到的是前一条的文件，发送线程又为当前这条开了新文件；会话里由下一次开播或停播收尾，这里补一次
        recorder.closeOpusFile();

        assertThat(senderError.get()).isNull();
        for (Instant createdAt : recorded) {
            Path path = audioPath(createdAt);
            if (!Files.exists(path)) {
                continue;
            }
            List<Long> positions = granulePositions(path);
            for (int i = 0; i < positions.size(); i++) {
                assertThat(positions.get(i)).isEqualTo(samplesPerFrame * (i + 1));
            }
        }
    }

    private Path audioPath(Instant createdAt) {
        return runtimePathConfig.resolveStorageKey(
                runtimePathConfig.recordingKey("dev-1", 1, MessageBO.SENDER_ASSISTANT, createdAt));
    }

    /** 按写入顺序读回每个音频包的 granule position */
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

    /** 编码前的 PCM 占位，只用于占住 onSendOpusFrame 的参考信号入参 */
    private static final byte[] PCM = new byte[AudioUtils.FRAME_SIZE * 2];

    /** 由真实编码器生成 count 个 60ms 非静音 Opus 帧 */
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
