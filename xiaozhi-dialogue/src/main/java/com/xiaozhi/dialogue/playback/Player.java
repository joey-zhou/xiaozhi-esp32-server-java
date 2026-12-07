package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 播放器基类：负责协议报文（tts start/sentence_start/stop 与音频帧）下发、设备状态边沿切换、
 * 已下发句子记录与回声比对，以及停播回调与录音委托。
 */
@Slf4j
public abstract class Player {

    private static final long RECENT_WINDOW_MS = 10_000;
    private static final int RECENT_LIMIT = 20;
    private static final long PLAYING_SENTENCE_WINDOW_MS = 6_000;
    private static final double FUZZY_ECHO_RATIO = 0.8;

    /** 语气词的同音写法折成一个字，识别结果与合成文本用字常不一致 */
    private static final Map<Character, Character> INTERJECTION_VARIANTS = Map.ofEntries(
            Map.entry('欸', '哎'), Map.entry('诶', '哎'), Map.entry('唉', '哎'), Map.entry('嗳', '哎'), Map.entry('嘿', '哎'),
            Map.entry('唔', '嗯'), Map.entry('恩', '嗯'),
            Map.entry('噢', '哦'), Map.entry('喔', '哦'),
            Map.entry('呀', '啊'), Map.entry('呐', '啊'));

    private record RecentSentence(String normalized, long sentAtMillis) {}

    /** 默认情况下为 false，随下行 start/stop 报文切换 */
    @Getter
    private volatile boolean isPlaying;

    /** 工具调用期间暂不因队列排空而发 tts stop */
    @Getter
    @Setter
    private volatile boolean toolCalling;

    /** 停播后的一次性回调（仅播放包与 Persona 使用，用于告别后关会话） */
    @Setter
    private volatile Runnable functionAfterChat;

    /** 每次发出 tts stop 都会触发的回调，Persona 据此判定本轮回复已完整播出 */
    @Setter
    private volatile Runnable onPlaybackStopped;

    protected final ChatSession session;
    protected final OpusProcessor opusProcessor = new OpusProcessor();
    private final MessageSender messageService;

    /** 可选的 Opus 录制组件：将播放器发送的 Opus 帧同时写入 OGG 文件 */
    @Setter
    @Getter
    private OpusRecorder opusRecorder;

    /** 本轮已下发过的回复句（不含问候、提示、推送），供打断截断历史 */
    private final List<String> spokenSentences = new CopyOnWriteArrayList<>();
    /** 最近下发过的所有句子及下发时刻，用于回声比对 */
    private final Deque<RecentSentence> recentSentences = new ConcurrentLinkedDeque<>();

    protected Player(ChatSession session, MessageSender messageService) {
        this.session = session;
        this.messageService = messageService;
    }

    protected void setPlaying(boolean playing) {
        this.isPlaying = playing;
    }

    public void sendStt(String userText) {
        messageService.sendSttMessage(session, userText);
    }

    /** 发送 TTS 开始消息 */
    protected void sendStart() {
        messageService.sendTtsMessage(session, null, "start");
        setPlaying(true);
        session.transitionTo(DeviceState.SPEAKING);
    }

    /**
     * 发送 TTS 句子开始消息
     *
     * @param reply 该句是否本轮 LLM 回复，只有回复句子计入打断截断
     */
    protected void sendSentenceStart(String text, boolean reply) {
        if (reply) {
            spokenSentences.add(text);
        }
        recentSentences.addLast(new RecentSentence(normalize(text), DateUtils.millis()));
        while (recentSentences.size() > RECENT_LIMIT) {
            recentSentences.pollFirst();
        }
        messageService.sendTtsMessage(session, text, "sentence_start");
    }

    /**
     * 识别文本是否就是设备拾回的自己的声音。
     * 最近 10 秒内下发过的句子：去标点空白后相等，或不少于 5 字且被包含；
     * 正在播放时对最近 6 秒内下发的句子启用至少 3 字的顺序模糊比对。
     */
    public boolean recentlySpoke(String text) {
        String normalized = normalize(text);
        if (normalized.isEmpty()) {
            return false;
        }
        long now = DateUtils.millis();
        long since = now - RECENT_WINDOW_MS;
        long playingSince = now - PLAYING_SENTENCE_WINDOW_MS;
        int len = normalized.codePointCount(0, normalized.length());
        for (RecentSentence recent : recentSentences) {
            if (recent.sentAtMillis() < since) {
                continue;
            }
            String candidate = recent.normalized();
            if (candidate.equals(normalized) || (len >= 5 && candidate.contains(normalized))) {
                return true;
            }
            if (isPlaying && recent.sentAtMillis() >= playingSince && len >= 3
                    && subsequenceLength(normalized, candidate) * 1.0 / len > FUZZY_ECHO_RATIO) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        String stripped = text.replaceAll("[\\p{P}\\p{S}\\s]", "").toLowerCase();
        StringBuilder folded = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            folded.append(INTERJECTION_VARIANTS.getOrDefault(c, c));
        }
        return folded.toString();
    }

    /** 最长公共子序列长度 */
    static int subsequenceLength(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                cur[j] = a.charAt(i - 1) == b.charAt(j - 1) ? prev[j - 1] + 1 : Math.max(prev[j], cur[j - 1]);
            }
            int[] swap = prev;
            prev = cur;
            cur = swap;
        }
        return prev[b.length()];
    }

    /** 新一轮回复开始前清空 */
    public void resetSpokenSentences() {
        spokenSentences.clear();
    }

    /** 本轮已开始下发的句子，按下发顺序 */
    public List<String> spokenSentences() {
        return List.copyOf(spokenSentences);
    }

    /** 本轮已开始下发的句子拼成的文本，没有则为空串 */
    public String spokenText() {
        return String.join("", spokenSentences);
    }

    /** 仅开启服务端 AEC 时随帧保留编码前 PCM */
    protected boolean needsReferencePcm() {
        return opusRecorder != null && opusRecorder.needsReferencePcm();
    }

    /**
     * 发送 Opus 帧数据
     *
     * @param referencePcm 该帧编码前的 PCM，直接作为服务端 AEC 的参考信号；无源 PCM 时传 null 由 AEC 侧解码补上
     * @param tag          属于哪一轮回复，只有回复帧写进录音；非回复为 null
     */
    protected void sendOpusFrame(byte[] opusFrame, byte[] referencePcm, ReplyTag tag) {
        long timestamp = DateUtils.millis() & 0xFFFFFFFFL;
        messageService.sendBinaryMessage(session, opusFrame, timestamp);
        if (opusRecorder == null) {
            return;
        }
        if (tag != null) {
            opusRecorder.onSendReplyFrame(opusFrame, referencePcm, timestamp, tag);
        } else {
            opusRecorder.onSendUnrecordedFrame(opusFrame, referencePcm, timestamp);
        }
    }

    /** 下发一帧静音，保持设备播放时间轴连续。只作为 AEC 参考，不计入录音 */
    protected void sendSilenceFrame() {
        long timestamp = DateUtils.millis() & 0xFFFFFFFFL;
        byte[] frame = OpusProcessor.silenceFrame();
        messageService.sendBinaryMessage(session, frame, timestamp);
        if (opusRecorder != null) {
            opusRecorder.onSendSilenceFrame(frame, timestamp);
        }
    }

    /** 发送表情信息 */
    protected void sendEmotion(String emotion) {
        messageService.sendEmotion(session, emotion);
    }

    /** 打断：停播并无条件发 tts stop、收尾录音、执行告别回调；设备状态由打断方按原因切 */
    public void abort() {
        try {
            stop();
        } catch (Exception e) {
            log.warn("停止播放器失败 - SessionId: {}", session.getSessionId(), e);
        }
        try {
            messageService.sendTtsMessage(session, null, "stop");
            setPlaying(false);
        } finally {
            closeRecording();
        }
        runAfterChat();
    }

    /** 自然播完时发 tts stop、切回 LISTENING、关录音并跑停播回调 */
    protected void sendStop() {
        try {
            try {
                messageService.sendTtsMessage(session, null, "stop");
                setPlaying(false);
                session.transitionTo(DeviceState.LISTENING);
            } finally {
                closeRecording();
            }
            Runnable stopped = onPlaybackStopped;
            if (stopped != null) {
                stopped.run();
            }
            runAfterChat();
        } catch (Exception e) {
            log.warn("发送停止消息失败 - SessionId: {}", session.getSessionId(), e);
        }
    }

    private void closeRecording() {
        if (opusRecorder != null) {
            opusRecorder.onSendStop();
        }
    }

    /** 停播后的一次性回调（如告别后关会话）：先取本地再清空再跑，不会跑两次 */
    private void runAfterChat() {
        Runnable afterChat = functionAfterChat;
        if (afterChat != null) {
            functionAfterChat = null;
            afterChat.run();
        }
    }

    /** 播放非回复音频（问候语、提示、音乐等） */
    public CompletableFuture<PlaybackResult> play(Flux<Speech> speechFlux) {
        return play(speechFlux, null);
    }

    /**
     * @param tag 属于哪一轮回复，非回复音频为 null；只有回复句子计入打断截断、写进录音
     * @return 这一次的结果：帧都发完、被 stop，或一帧都没出
     */
    public abstract CompletableFuture<PlaybackResult> play(Flux<Speech> speechFlux, ReplyTag tag);

    public CompletableFuture<PlaybackResult> play(Path audioPath) {
        return play("", audioPath);
    }

    public CompletableFuture<PlaybackResult> play(String text, Path audioPath) {
        if (!audioPath.toFile().exists()) {
            log.warn("音频文件不存在: {} - SessionId: {}", audioPath, session.getSessionId());
            return CompletableFuture.completedFuture(PlaybackResult.FAILED);
        }
        try {
            return playChunks(text, AudioUtils.readAsPcmChunks(audioPath.toString()));
        } catch (IOException e) {
            throw new UncheckedIOException("读取音频文件失败: " + audioPath, e);
        }
    }

    /**
     * 播放已读入内存的音频。
     *
     * @param audioName 判断音频格式用的文件名或存储路径，只取扩展名
     */
    public CompletableFuture<PlaybackResult> play(String text, byte[] audioData, String audioName) {
        if (audioData == null || audioData.length == 0) {
            log.warn("音频数据为空: {} - SessionId: {}", audioName, session.getSessionId());
            return CompletableFuture.completedFuture(PlaybackResult.FAILED);
        }
        try {
            return playChunks(text, AudioUtils.readAsPcmChunks(audioData, audioName));
        } catch (IOException e) {
            throw new UncheckedIOException("解码音频失败: " + audioName, e);
        }
    }

    /** 首块带上文本，后续块只带音频，与设备约定的 sentence_start 时机对齐 */
    private CompletableFuture<PlaybackResult> playChunks(String text, List<byte[]> chunks) {
        AtomicBoolean first = new AtomicBoolean(true);
        return play(Flux.fromIterable(chunks)
                .map(chunk -> first.compareAndSet(true, false) ? new Speech(chunk, text) : new Speech(chunk)));
    }

    /** 检查播放器是否有内容正在播放或待播放，用于打断判断 */
    public boolean hasContent() {
        return isPlaying;
    }

    /** 待播内容是否已全部下发：为 true 且合成器已空闲，说明用户听到了完整回复 */
    public boolean isDrained() {
        return true;
    }

    /** 暂停下发，尚未开始的播放也不会开始；超过 maxMillis 未 resume 则自动恢复 */
    public void pause(long maxMillis) {
    }

    public void resume() {
    }

    public boolean isPaused() {
        return false;
    }

    /** 用于中断或用户打断时清理资源；自然说完走 sendStop，内部不调本方法 */
    public void stop() {
        setPlaying(false);
    }
}
