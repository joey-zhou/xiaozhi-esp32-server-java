package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.SerialTaskRegistry;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MessageBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.message.service.MessageService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import lombok.extern.slf4j.Slf4j;
import org.gagravarr.opus.OpusAudioData;
import org.gagravarr.opus.OpusFile;
import org.gagravarr.opus.OpusInfo;
import org.gagravarr.opus.OpusTags;

import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Opus 回复录音组件：按 {@link ReplyTag} 将同一轮回复帧写入单个 OGG/Opus 文件并同步喂 AEC 参考。
 * 换标签、轮次结束后的停播或打断时在锁外关文件，再按轮次串行键异步上传并回填消息。
 */
@Slf4j
public class OpusRecorder {

    private final ChatSession session;
    private final MessageService messageService;
    private final AecService aecService;
    private final StorageServiceFactory storageServiceFactory;
    private final RuntimePathConfig runtimePathConfig;

    /** 开文件、写帧在锁里做 */
    private final ReentrantLock lock = new ReentrantLock();
    private String audioKey;
    private OpusFile opusFile;
    private Instant opusFileCreatedAt;
    /** 正在写的文件属于哪一轮 */
    private ReplyTag openTag;
    /** 48kHz 采样累加值；若恒为 0，符合规范的解码器会按 end-trim 裁成 0 时长 */
    private long granulePosition;
    /** 已收尾的轮次，防止打断后在途残帧为同一消息重开文件覆盖原录音 */
    private ReplyTag closedTag;

    /** 从文件摘下、待锁外关闭与写库的那一个 */
    private record Closing(OpusFile file, String key, Instant createdAt, ReplyTag tag) {}

    public OpusRecorder(ChatSession session, MessageService messageService, AecService aecService,
                        StorageServiceFactory storageServiceFactory, RuntimePathConfig runtimePathConfig) {
        this.session = session;
        this.messageService = messageService;
        this.aecService = aecService;
        this.storageServiceFactory = storageServiceFactory;
        this.runtimePathConfig = runtimePathConfig;
    }

    /** 本会话是否在做服务端 AEC，未开启时下发帧不必保留编码前 PCM */
    public boolean needsReferencePcm() {
        return aecService != null && aecService.isActive(session.getSessionId());
    }

    /**
     * @param referencePcm 该帧编码前的 PCM，无源 PCM 时为 null
     */
    public void onSendReplyFrame(byte[] opusFrame, byte[] referencePcm, long timestamp, ReplyTag tag) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, referencePcm, timestamp);
        }

        Closing previous = null;
        lock.lock();
        try {
            if (opusFile != null && openTag != tag) {
                previous = detachLocked();
            }
            if (opusFile == null && tag != closedTag && tag.assistantMessageCreatedAt() != null) {
                openOpusFileLocked(tag);
            }
            if (opusFile != null) {
                OpusAudioData audioData = new OpusAudioData(opusFrame);
                granulePosition += audioData.getNumberOfSamples();
                audioData.setGranulePosition(granulePosition);
                opusFile.writeAudioData(audioData);
            }
        } finally {
            lock.unlock();
        }
        finish(previous);
    }

    /** 非回复帧（问候、告别、故障提示等）只作为 AEC 参考，不写录音也不收尾正在写的回复 */
    public void onSendUnrecordedFrame(byte[] opusFrame, byte[] referencePcm, long timestamp) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, referencePcm, timestamp);
        }
    }

    /** 静音帧只作为 AEC 参考，不写入录音；源 PCM 是常量，不必解码 */
    public void onSendSilenceFrame(byte[] opusFrame, long timestamp) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, OpusProcessor.silencePcm(), timestamp);
        }
    }

    /** 自然停播：本轮已说完才收尾，句间断流续写同一个文件 */
    public void onSendStop() {
        closeIf(true);
    }

    /** 打断或会话关闭：立即收尾 */
    public void closeOpusFile() {
        closeIf(false);
    }

    private void closeIf(boolean requireFinished) {
        Closing closing;
        lock.lock();
        try {
            closing = opusFile != null && (!requireFinished || openTag.finished()) ? detachLocked() : null;
        } finally {
            lock.unlock();
        }
        finish(closing);
    }

    private void openOpusFileLocked(ReplyTag tag) {
        openTag = tag;
        opusFileCreatedAt = tag.assistantMessageCreatedAt();
        granulePosition = 0;
        DeviceBO device = session.getDevice();
        audioKey = runtimePathConfig.recordingKey(device.getDeviceId(), device.getRoleId(),
                MessageBO.SENDER_ASSISTANT, opusFileCreatedAt);
        try {
            Path file = runtimePathConfig.resolveStorageKey(audioKey);
            Files.createDirectories(file.getParent());
            OpusInfo info = new OpusInfo();
            info.setSampleRate(AudioUtils.SAMPLE_RATE);
            info.setNumChannels(AudioUtils.CHANNELS);
            info.setPreSkip(0);
            OpusTags tags = new OpusTags();
            tags.addComment("TITLE", "Xiaozhi TTS Audio");
            tags.addComment("ARTIST", "Xiaozhi ESP32 Server");
            opusFile = new OpusFile(new FileOutputStream(file.toFile()), info, tags);
        } catch (IOException e) {
            log.error("无法创建Opus音频文件 - SessionId: {}", session.getSessionId(), e);
        }
    }

    private Closing detachLocked() {
        Closing closing = new Closing(opusFile, audioKey, opusFileCreatedAt, openTag);
        closedTag = openTag;
        opusFile = null;
        openTag = null;
        return closing;
    }

    /** 关闭文件同步做，时长回读、上传与写库排进这一轮的落库队列，让开 tts stop 的下发路径 */
    private void finish(Closing closing) {
        if (closing == null) {
            return;
        }
        try {
            closing.file().close();
        } catch (Exception e) {
            log.error("无法关闭Opus音频文件: {} - SessionId: {}", closing.key(), session.getSessionId(), e);
            return;
        }
        SerialTaskRegistry.submit(closing.tag().serialKey(), () -> updateMessage(closing));
    }

    private void updateMessage(Closing closing) {
        Path file = runtimePathConfig.resolveStorageKey(closing.key());
        BigDecimal duration = BigDecimal.valueOf(AudioUtils.getAudioDuration(file));

        String storedPath = closing.key();
        try {
            storedPath = storageServiceFactory.getStorageService().upload(file, closing.key());
        } catch (Exception e) {
            log.warn("上传AI回复音频失败，保留本地路径: {} - SessionId: {}", closing.key(), session.getSessionId(), e);
        }

        messageService.updateAssistantAudio(
                closing.tag().ownerId(),
                closing.tag().roleId(),
                DateUtils.toDateTime(closing.createdAt().truncatedTo(ChronoUnit.SECONDS)),
                storedPath,
                duration);
    }
}
