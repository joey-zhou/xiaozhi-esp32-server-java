package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.ai.llm.memory.Conversation;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.common.SerialTaskRegistry;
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
import com.xiaozhi.common.model.bo.MessageBO;

import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Opus 回复录音组件：将播放器发送给设备的回复帧写入 OGG/Opus 文件并同步喂 AEC 参考。
 * 停播或打断时在锁外关文件，再按会话串行键异步上传并回填消息。
 */
@Slf4j
public class OpusRecorder {

    private final ChatSession session;
    private final MessageService messageService;
    private final AecService aecService;
    private final StorageServiceFactory storageServiceFactory;
    private final RuntimePathConfig runtimePathConfig;

    private String audioKey;
    private OpusFile opusFile;
    private Instant opusFileCreatedAt;
    /** 48kHz 采样累加值；若恒为 0，符合规范的解码器会按 end-trim 裁成 0 时长 */
    private long granulePosition;
    /** 已收尾的助手消息时间戳，防止打断后在途残帧重开文件覆盖原录音 */
    private Instant closedCreatedAt;

    private Instant assistantMessageCreatedAt;

    public OpusRecorder(ChatSession session, MessageService messageService, AecService aecService,
                        StorageServiceFactory storageServiceFactory, RuntimePathConfig runtimePathConfig) {
        this.session = session;
        this.messageService = messageService;
        this.aecService = aecService;
        this.storageServiceFactory = storageServiceFactory;
        this.runtimePathConfig = runtimePathConfig;
    }

    public synchronized Instant getAssistantMessageCreatedAt() {
        return assistantMessageCreatedAt;
    }

    public synchronized void setAssistantMessageCreatedAt(Instant assistantMessageCreatedAt) {
        this.assistantMessageCreatedAt = assistantMessageCreatedAt;
    }

    public void onSendStart() {
        closeOpusFile();
    }

    /**
     * 本会话是否在做服务端 AEC。没做的话下发帧不必带着编码前的 PCM，留着只是白占内存
     */
    public boolean needsReferencePcm() {
        return aecService != null && aecService.isActive(session.getSessionId());
    }

    /**
     * @param referencePcm 该帧编码前的 PCM，缓存命中直读的帧没有源 PCM，为 null
     */
    public void onSendOpusFrame(byte[] opusFrame, byte[] referencePcm, long timestamp) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, referencePcm, timestamp);
        }

        synchronized (this) {
            if (opusFile == null && assistantMessageCreatedAt != null
                    && !assistantMessageCreatedAt.equals(closedCreatedAt)) {
                openOpusFileLocked();
            }
            if (opusFile != null) {
                OpusAudioData audioData = new OpusAudioData(opusFrame);
                granulePosition += audioData.getNumberOfSamples();
                audioData.setGranulePosition(granulePosition);
                opusFile.writeAudioData(audioData);
            }
        }
    }

    /**
     * 不属于任何一条助手消息的帧（问候、告别、故障提示）只作为 AEC 参考，不写入录音，
     * 否则会续写进上一条助手消息的录音里
     */
    public void onSendUnrecordedFrame(byte[] opusFrame, byte[] referencePcm, long timestamp) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, referencePcm, timestamp);
        }
    }

    /**
     * 静音帧只作为 AEC 参考，不写入录音。静音帧的源 PCM 是常量，不必解码
     */
    public void onSendSilenceFrame(byte[] opusFrame, long timestamp) {
        if (aecService != null) {
            aecService.feedReference(session.getSessionId(), opusFrame, OpusProcessor.silencePcm(), timestamp);
        }
    }

    public void onSendStop() {
        closeOpusFile();
    }

    private void openOpusFileLocked() {
        opusFileCreatedAt = assistantMessageCreatedAt;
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

    /**
     * 关闭文件同步做，时长回读、上传与写库排进会话落库队列。
     * 后者必须让开 tts stop 的下发路径，且不能读 audioKey/opusFileCreatedAt 字段（下一轮会覆盖）。
     * 文件在锁内摘下、锁外关闭：摘下之后播放线程已碰不到它，落盘不必挡住发帧。
     */
    public void closeOpusFile() {
        OpusFile file;
        String closedKey;
        Instant createdAt;
        synchronized (this) {
            if (opusFile == null) {
                return;
            }
            file = opusFile;
            opusFile = null;
            closedKey = audioKey;
            createdAt = opusFileCreatedAt;
            closedCreatedAt = createdAt;
        }
        Persona persona = session.getPersona();
        try {
            file.close();
        } catch (Exception e) {
            log.error("无法关闭Opus音频文件: {}", closedKey, e);
            return;
        }
        if (persona == null || createdAt == null || closedKey == null) {
            return;
        }
        Conversation conversation = persona.getConversation();
        SerialTaskRegistry.submit(conversation.getSessionId(),
                () -> updateMessage(conversation, closedKey, createdAt));
    }

    private void updateMessage(Conversation conversation, String key, Instant createdAt) {
        Path file = runtimePathConfig.resolveStorageKey(key);
        BigDecimal duration = BigDecimal.valueOf(AudioUtils.getAudioDuration(file));

        String storedPath = key;
        try {
            storedPath = storageServiceFactory.getStorageService().upload(file, key);
        } catch (Exception e) {
            log.warn("上传AI回复音频失败，保留本地路径: {}", key, e);
        }

        messageService.updateAssistantAudio(
            conversation.getOwnerId(),
            conversation.getRoleId(),
            DateUtils.toDateTime(createdAt.truncatedTo(ChronoUnit.SECONDS)),
            storedPath,
            duration
        );
    }
}
