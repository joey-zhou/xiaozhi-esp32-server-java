package com.xiaozhi.dialogue.audio;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.audio.vad.SileroVadModel;
import com.xiaozhi.dialogue.audio.vad.VadModel.InferenceResult;
import com.xiaozhi.dialogue.event.TtsPlaybackCompletedEvent;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 语音活动检测服务：按会话串行完成 Opus 解码、AEC、Silero 断句状态机与工作缓冲管理。
 */
@Slf4j
@Service
public class VadService {

    /** VadState 自身作为会话锁，避免状态与锁分离导致竞态 */
    private final ConcurrentHashMap<String, VadState> states = new ConcurrentHashMap<>();

    @Value("${xiaozhi.vad.prebuffer.ms:500}")
    private int preBufferMs;

    @Value("${xiaozhi.vad.tail.keep.ms:300}")
    private int tailKeepMs;

    /** 单段识别流上限，必须低于识别流 90s 超时 */
    @Value("${xiaozhi.vad.segment-ms:60000}")
    private int segmentMs;

    /** 单次说话总天花板，到点强制收句并丢弃后续音频直到停顿 */
    @Value("${xiaozhi.vad.max-speech-ms:300000}")
    private int maxSpeechMs;

    private static final int SILENCE_FRAME_THRESHOLD = 2;
    private static final int VAD_SAMPLE_SIZE = AudioUtils.BUFFER_SIZE;
    private static final int VAD_CONTEXT_SIZE = SileroVadModel.CONTEXT_SIZE;
    /** 连续静音满此帧数重置 GRU 隐状态，防止长静音深度收敛 */
    private static final int SILENCE_RESET_FRAMES = 30;
    private static final int PCM_BYTES_PER_MS = AudioUtils.pcmBytes(1);

    private static final VadResult RESULT_NO_SPEECH = new VadResult(VadStatus.NO_SPEECH, null);
    private static final VadResult RESULT_ERROR = new VadResult(VadStatus.ERROR, null);

    /** 一次会话内使用的角色 VAD 阈值，未配置项使用 RoleBO 默认值 */
    private record RoleThresholds(float speech, float silence, float energy, int silenceMs) {
        private static final RoleThresholds DEFAULTS = new RoleThresholds(
                RoleBO.DEFAULT_VAD_SPEECH_TH, RoleBO.DEFAULT_VAD_SILENCE_TH,
                RoleBO.DEFAULT_VAD_ENERGY_TH, RoleBO.DEFAULT_VAD_SILENCE_MS);
    }

    @Resource
    private SileroVadModel vadModel;

    @Resource
    private RoleService roleService;

    @Resource
    private SessionManager sessionManager;

    @Resource
    private AecService aecService;

    @PreDestroy
    public void cleanup() {
        states.clear();
    }

    private class VadState {
        private boolean autoSegment = true;
        private RoleThresholds thresholds = RoleThresholds.DEFAULTS;
        private boolean speaking;
        /** 静音起点（单调时钟纳秒），0 表示未在静音中 */
        private long silenceTime;
        private int consecutiveSilenceFrames;
        private int consecutiveSpeechFrames;
        private int silenceFrameCount;
        private int spokenMs;
        private int segmentSpokenMs;
        private boolean truncated;

        private float[][][] sileroState = new float[2][1][128];
        private float[] sampleCarryOver = new float[0];
        private float[] vadContext = new float[VAD_CONTEXT_SIZE];

        private final LinkedList<byte[]> preBuffer = new LinkedList<>();
        private int preBufferSize;
        private final int maxPreBufferSize;

        private final List<byte[]> pcmData = new ArrayList<>();
        private int pcmDataSize;
        private final int maxPcmSize;

        private final OpusProcessor opusProcessor = new OpusProcessor();

        VadState() {
            this.maxPreBufferSize = preBufferMs * PCM_BYTES_PER_MS;
            this.maxPcmSize = (segmentMs + preBufferMs) * PCM_BYTES_PER_MS;
        }

        void setSpeaking(boolean speaking) {
            this.speaking = speaking;
            if (speaking) {
                silenceTime = 0;
            } else if (silenceTime == 0) {
                silenceTime = monotonicNow();
            }
        }

        private static long monotonicNow() {
            long now = System.nanoTime();
            return now == 0 ? 1 : now;
        }

        int getSilenceDuration() {
            return silenceTime == 0 ? 0 : (int) DateUtils.elapsedMillis(silenceTime);
        }

        void updateSilence(boolean isSilent) {
            if (isSilent) {
                consecutiveSilenceFrames++;
                consecutiveSpeechFrames = 0;
                if (silenceTime == 0) {
                    silenceTime = monotonicNow();
                }
                return;
            }
            consecutiveSpeechFrames++;
            if (consecutiveSpeechFrames >= SILENCE_FRAME_THRESHOLD) {
                consecutiveSilenceFrames = 0;
                silenceTime = 0;
                silenceFrameCount = 0;
            }
        }

        void addToPreBuffer(byte[] data) {
            if (speaking) {
                return;
            }
            preBuffer.add(data.clone());
            preBufferSize += data.length;
            while (preBufferSize > maxPreBufferSize && !preBuffer.isEmpty()) {
                preBufferSize -= preBuffer.removeFirst().length;
            }
        }

        byte[] drainPreBuffer() {
            if (preBuffer.isEmpty()) {
                return new byte[0];
            }
            byte[] result = new byte[preBufferSize];
            int offset = 0;
            for (byte[] chunk : preBuffer) {
                System.arraycopy(chunk, 0, result, offset, chunk.length);
                offset += chunk.length;
            }
            preBuffer.clear();
            preBufferSize = 0;
            return result;
        }

        void addPcm(byte[] pcm) {
            if (pcm == null || pcm.length == 0 || pcmDataSize >= maxPcmSize) {
                return;
            }
            pcmData.add(pcm.clone());
            pcmDataSize += pcm.length;
        }

        void removeLastPcmFrame() {
            if (pcmData.isEmpty()) {
                return;
            }
            pcmDataSize -= pcmData.remove(pcmData.size() - 1).length;
        }

        List<byte[]> getPcmData() {
            return new ArrayList<>(pcmData);
        }

        void clearPcm() {
            pcmData.clear();
            pcmDataSize = 0;
        }

        void resetModel() {
            sileroState = new float[2][1][128];
            sampleCarryOver = new float[0];
            vadContext = new float[VAD_CONTEXT_SIZE];
        }

        void reset() {
            speaking = false;
            silenceTime = 0;
            consecutiveSilenceFrames = 0;
            consecutiveSpeechFrames = 0;
            silenceFrameCount = 0;
            resetModel();
            preBuffer.clear();
            preBufferSize = 0;
            spokenMs = 0;
            segmentSpokenMs = 0;
            truncated = false;
            clearPcm();
        }
    }

    public void initSession(String sessionId) {
        initSession(sessionId, true);
    }

    /**
     * @param autoSegment 是否由服务端 VAD 断句。manual 传 false，仍做解码与 AEC，只是不跑断句状态机
     */
    public void initSession(String sessionId, boolean autoSegment) {
        RoleThresholds thresholds = readRoleThresholds(sessionId);
        VadState state = states.computeIfAbsent(sessionId, k -> new VadState());
        synchronized (state) {
            state.reset();
            state.autoSegment = autoSegment;
            state.thresholds = thresholds;
        }
    }

    private RoleThresholds readRoleThresholds(String sessionId) {
        ChatSession chatSession = sessionManager.getSession(sessionId);
        DeviceBO device = chatSession != null ? chatSession.getDevice() : null;
        if (device == null || device.getRoleId() == null) {
            return RoleThresholds.DEFAULTS;
        }
        RoleBO role = roleService.getBO(device.getRoleId());
        if (role == null) {
            return RoleThresholds.DEFAULTS;
        }
        return new RoleThresholds(
                Optional.ofNullable(role.getVadSpeechTh()).orElse(RoleBO.DEFAULT_VAD_SPEECH_TH),
                Optional.ofNullable(role.getVadSilenceTh()).orElse(RoleBO.DEFAULT_VAD_SILENCE_TH),
                Optional.ofNullable(role.getVadEnergyTh()).orElse(RoleBO.DEFAULT_VAD_ENERGY_TH),
                Optional.ofNullable(role.getVadSilenceMs()).orElse(RoleBO.DEFAULT_VAD_SILENCE_MS));
    }

    /** 重新读取指定会话的角色阈值快照，供角色变更广播调用 */
    public void refreshRoleThresholds(String sessionId) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return;
        }
        RoleThresholds thresholds = readRoleThresholds(sessionId);
        synchronized (state) {
            if (states.get(sessionId) == state) {
                state.thresholds = thresholds;
            }
        }
    }

    public boolean isSessionInitialized(String sessionId) {
        return states.containsKey(sessionId);
    }

    public VadResult processAudio(String sessionId, byte[] opusData) {
        return processAudio(sessionId, opusData, 0);
    }

    /**
     * @param echoTimestamp 设备回显的下行帧时间戳，0 表示无；透传给 AEC 做参考对齐
     */
    public VadResult processAudio(String sessionId, byte[] opusData, long echoTimestamp) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return null;
        }
        synchronized (state) {
            try {
                if (states.get(sessionId) != state) {
                    return null;
                }
                byte[] pcmData = decodePcm(sessionId, state, opusData);
                if (pcmData == null) {
                    return RESULT_ERROR;
                }
                if (pcmData.length == 0) {
                    return RESULT_NO_SPEECH;
                }
                if (aecService != null) {
                    pcmData = aecService.process(sessionId, pcmData, echoTimestamp);
                }

                VadResult limitResult = checkSpeechLimits(sessionId, state, pcmData, pcmData.length / PCM_BYTES_PER_MS);
                if (limitResult != null) {
                    return limitResult;
                }
                if (!state.autoSegment) {
                    return handleManualMode(state, pcmData);
                }
                return handleAutoSegment(sessionId, state, pcmData);
            } catch (Exception e) {
                log.error("VAD处理音频失败 - SessionId: {}", sessionId, e);
                return RESULT_ERROR;
            }
        }
    }

    /** 解码失败返回 null，空帧返回空数组 */
    private byte[] decodePcm(String sessionId, VadState state, byte[] opusData) {
        try {
            byte[] pcm = state.opusProcessor.opusToPcm(opusData);
            return pcm == null ? new byte[0] : pcm;
        } catch (Exception e) {
            log.warn("Opus解码失败 - SessionId: {}", sessionId, e);
            return null;
        }
    }

    private VadResult checkSpeechLimits(String sessionId, VadState state, byte[] pcmData, int frameMs) {
        if (!state.speaking) {
            return null;
        }
        state.spokenMs += frameMs;
        state.segmentSpokenMs += frameMs;
        if (state.spokenMs >= maxSpeechMs) {
            state.setSpeaking(false);
            state.silenceFrameCount = 0;
            state.truncated = true;
            log.info("单次说话达到上限 {}ms，强制收句，后续音频丢弃到停顿为止 - SessionId: {}", maxSpeechMs, sessionId);
            return new VadResult(VadStatus.SPEECH_END, pcmData);
        }
        if (state.segmentSpokenMs >= segmentMs) {
            List<byte[]> segmentPcm = state.getPcmData();
            state.clearPcm();
            state.addPcm(pcmData);
            state.segmentSpokenMs = 0;
            log.info("单段语音达到 {}ms，切换识别流继续 - SessionId: {}", segmentMs, sessionId);
            return new VadResult(VadStatus.SPEECH_ROTATE, pcmData, segmentPcm);
        }
        return null;
    }

    private VadResult handleManualMode(VadState state, byte[] pcmData) {
        if (state.truncated) {
            return RESULT_NO_SPEECH;
        }
        if (!state.speaking) {
            state.clearPcm();
            state.setSpeaking(true);
            state.spokenMs = 0;
            state.segmentSpokenMs = 0;
            state.addPcm(pcmData);
            return new VadResult(VadStatus.SPEECH_START, pcmData);
        }
        state.addPcm(pcmData);
        return new VadResult(VadStatus.SPEECH_CONTINUE, pcmData);
    }

    private VadResult handleAutoSegment(String sessionId, VadState state, byte[] pcmData) {
        float[] samples = AudioUtils.pcm16ToFloats(pcmData);
        float energy = calcEnergy(samples);
        float speechProb = Math.min(1.0f, detectSpeech(state, samples));
        state.addToPreBuffer(pcmData);

        boolean hasEnergy = energy > state.thresholds.energy();
        boolean isSpeech = speechProb > state.thresholds.speech() && hasEnergy;
        boolean isSilence = speechProb < state.thresholds.silence() || !hasEnergy;
        state.updateSilence(isSilence);

        if (state.consecutiveSilenceFrames >= SILENCE_RESET_FRAMES) {
            state.resetModel();
            state.consecutiveSilenceFrames = 0;
        }

        if (state.truncated) {
            if (isSilence && state.getSilenceDuration() > state.thresholds.silenceMs()) {
                state.truncated = false;
            }
            return RESULT_NO_SPEECH;
        }
        if (!state.speaking && isSpeech && state.consecutiveSpeechFrames >= 2) {
            return startSpeech(sessionId, state, pcmData, speechProb, energy);
        }
        if (state.speaking && isSilence) {
            return handleSpeakingSilence(sessionId, state, pcmData);
        }
        if (state.speaking) {
            state.addPcm(pcmData);
            state.silenceFrameCount = 0;
            return new VadResult(VadStatus.SPEECH_CONTINUE, pcmData);
        }
        return RESULT_NO_SPEECH;
    }

    private VadResult startSpeech(String sessionId, VadState state, byte[] pcmData, float speechProb, float energy) {
        state.clearPcm();
        state.setSpeaking(true);
        state.spokenMs = 0;
        state.segmentSpokenMs = 0;
        state.silenceFrameCount = 0;

        log.debug("检测到语音开始 - SessionId: {}, 概率: {}, 能量: {}, 阈值: {}",
                sessionId, String.format("%.4f", speechProb),
                String.format("%.6f", energy), String.format("%.4f", state.thresholds.speech()));

        byte[] preBufferData = state.drainPreBuffer();
        byte[] result = preBufferData.length > 0 ? preBufferData : pcmData;
        state.addPcm(result);
        return new VadResult(VadStatus.SPEECH_START, result);
    }

    private VadResult handleSpeakingSilence(String sessionId, VadState state, byte[] pcmData) {
        int silenceDuration = state.getSilenceDuration();
        if (silenceDuration <= state.thresholds.silenceMs()) {
            state.addPcm(pcmData);
            state.silenceFrameCount++;
            return new VadResult(VadStatus.SPEECH_CONTINUE, pcmData);
        }
        state.setSpeaking(false);
        int silenceToRemoveMs = silenceDuration - tailKeepMs;
        if (silenceToRemoveMs > 0 && state.silenceFrameCount > 0) {
            int count = state.silenceFrameCount;
            int framesToRemove = Math.min((int) Math.ceil((double) count * silenceToRemoveMs / silenceDuration), count);
            for (int i = 0; i < framesToRemove; i++) {
                state.removeLastPcmFrame();
            }
        }
        log.debug("语音结束，静音 {}ms - SessionId: {}", silenceDuration, sessionId);
        state.silenceFrameCount = 0;
        return new VadResult(VadStatus.SPEECH_END, pcmData);
    }

    private float detectSpeech(VadState state, float[] samples) {
        if (vadModel == null || samples == null || samples.length == 0) {
            return 0.0f;
        }
        try {
            float[] all;
            if (state.sampleCarryOver.length > 0) {
                all = new float[state.sampleCarryOver.length + samples.length];
                System.arraycopy(state.sampleCarryOver, 0, all, 0, state.sampleCarryOver.length);
                System.arraycopy(samples, 0, all, state.sampleCarryOver.length, samples.length);
            } else {
                all = samples;
            }

            float maxProb = 0.0f;
            int offset = 0;
            while (offset + VAD_SAMPLE_SIZE <= all.length) {
                float[] chunk = Arrays.copyOfRange(all, offset, offset + VAD_SAMPLE_SIZE);
                InferenceResult r = vadModel.infer(chunk, state.vadContext, state.sileroState);
                state.vadContext = Arrays.copyOfRange(chunk, chunk.length - VAD_CONTEXT_SIZE, chunk.length);
                state.sileroState = r.state;
                maxProb = Math.max(maxProb, r.probability);
                offset += VAD_SAMPLE_SIZE;
            }

            int remaining = all.length - offset;
            state.sampleCarryOver = remaining > 0 ? Arrays.copyOfRange(all, offset, all.length) : new float[0];
            return maxProb;
        } catch (Exception e) {
            log.warn("VAD推断失败", e);
            return 0.0f;
        }
    }

    private static float calcEnergy(float[] samples) {
        float sum = 0;
        for (float sample : samples) {
            sum += Math.abs(sample);
        }
        return sum / samples.length;
    }

    /** TTS 播放结束时重置 VAD 隐状态，清除播报期拾音对 GRU 的污染 */
    @EventListener
    public void onTtsPlaybackEnd(TtsPlaybackCompletedEvent event) {
        resetVadModelState(event.getSessionId());
    }

    public void resetVadModelState(String sessionId) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (states.get(sessionId) == state) {
                state.resetModel();
            }
        }
    }

    public void resetSession(String sessionId) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state) {
            if (states.get(sessionId) == state) {
                state.reset();
                states.remove(sessionId);
            }
        }
    }

    /** 手动模式 listen/stop 收句：原子检查并结束当前说话态 */
    public boolean finishSegment(String sessionId) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return false;
        }
        synchronized (state) {
            if (states.get(sessionId) != state) {
                return false;
            }
            state.truncated = false;
            if (!state.speaking) {
                return false;
            }
            state.setSpeaking(false);
            return true;
        }
    }

    public List<byte[]> getPcmData(String sessionId) {
        VadState state = states.get(sessionId);
        if (state == null) {
            return new ArrayList<>();
        }
        synchronized (state) {
            return state.getPcmData();
        }
    }

    public enum VadStatus {
        NO_SPEECH, SPEECH_START, SPEECH_CONTINUE, SPEECH_END, ERROR,
        /** 当前段到时长上限：识别侧终结当前流、起新流继续，不收句 */
        SPEECH_ROTATE
    }

    public static class VadResult {
        private final VadStatus status;
        private final byte[] data;
        private final List<byte[]> segmentPcm;

        public VadResult(VadStatus status, byte[] data) {
            this(status, data, null);
        }

        /** @param segmentPcm SPEECH_ROTATE 时交出的上一段整段 PCM，其余状态为 null */
        public VadResult(VadStatus status, byte[] data, List<byte[]> segmentPcm) {
            this.status = status;
            this.data = data;
            this.segmentPcm = segmentPcm;
        }

        public VadStatus getStatus() {
            return status;
        }

        public byte[] getProcessedData() {
            return data;
        }

        public List<byte[]> getSegmentPcm() {
            return segmentPcm;
        }
    }
}
