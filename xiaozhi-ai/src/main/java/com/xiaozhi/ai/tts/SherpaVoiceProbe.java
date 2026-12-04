package com.xiaozhi.ai.tts;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.resp.SherpaVoiceResp;
import com.xiaozhi.utils.DateUtils;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 扫描本地 sherpa-onnx 模型目录，识别模型类型（Kokoro / Matcha / VITS）和说话人列表。
 */
@Component
public class SherpaVoiceProbe {

    /** Kokoro voices.bin 每说话人 float32 张量字节数：v1.0 为 510×256×4，v0.19 为 511×256×4 */
    private static final long[] KOKORO_SPEAKER_BYTES = {510L * 256L * 4L, 511L * 256L * 4L};
    private static final long CACHE_TTL_MS = 60_000L;

    @Resource
    private RuntimePathConfig runtimePathConfig;

    private volatile List<SherpaVoiceResp> cachedVoices;
    private volatile long cachedAtMillis;

    public List<SherpaVoiceResp> listVoices() {
        List<SherpaVoiceResp> snapshot = cachedVoices;
        if (snapshot != null && DateUtils.millis() - cachedAtMillis < CACHE_TTL_MS) {
            return snapshot;
        }
        synchronized (this) {
            snapshot = cachedVoices;
            if (snapshot != null && DateUtils.millis() - cachedAtMillis < CACHE_TTL_MS) {
                return snapshot;
            }
            List<SherpaVoiceResp> scanned = scanVoices();
            cachedVoices = scanned;
            cachedAtMillis = DateUtils.millis();
            return scanned;
        }
    }

    private List<SherpaVoiceResp> scanVoices() {
        List<SherpaVoiceResp> voices = new ArrayList<>();
        File ttsDir = runtimePathConfig.resolveTtsModelsDir().toFile();
        File[] modelDirs = ttsDir.isDirectory() ? ttsDir.listFiles(File::isDirectory) : null;
        if (modelDirs == null) {
            return voices;
        }
        Arrays.sort(modelDirs, Comparator.comparing(File::getName));
        for (File modelDir : modelDirs) {
            voices.addAll(buildVoicesForModel(modelDir));
        }
        return voices;
    }

    private List<SherpaVoiceResp> buildVoicesForModel(File modelDir) {
        String dirName = modelDir.getName();
        File voicesBin = new File(modelDir, "voices.bin");
        if (voicesBin.exists()) {
            int speakers = countKokoroSpeakers(voicesBin);
            List<SherpaVoiceResp> voices = new ArrayList<>(speakers);
            for (int i = 0; i < speakers; i++) {
                voices.add(buildVoice(dirName, "kokoro", i, "Speaker-" + i));
            }
            return voices;
        }
        if (isMatchaDir(modelDir)) {
            return List.of(buildVoice(dirName, "matcha", 0, dirName));
        }
        if (dirName.contains("aishell3") || dirName.contains("vctk")) {
            List<SherpaVoiceResp> voices = new ArrayList<>(10);
            for (int i = 0; i < 10; i++) {
                voices.add(buildVoice(dirName, "vits", i, "Speaker-" + i));
            }
            return voices;
        }
        return List.of(buildVoice(dirName, "vits", 0, dirName));
    }

    private static boolean isMatchaDir(File modelDir) {
        File[] files = modelDir.listFiles();
        if (files == null) {
            return false;
        }
        for (File f : files) {
            String name = f.getName();
            if ((name.contains("vocoder") || name.contains("vocos")) && name.endsWith(".onnx")) {
                return true;
            }
        }
        return false;
    }

    private static SherpaVoiceResp buildVoice(String modelDir, String modelType, int speakerId, String label) {
        return new SherpaVoiceResp(label, modelDir + ":" + modelType + ":" + speakerId, "sherpa-onnx", modelDir);
    }

    /** 按已发布的两种张量长度推算 Kokoro speaker 数量，对不上时返回 1 */
    private static int countKokoroSpeakers(File voicesBin) {
        long size = voicesBin.length();
        if (size > 0) {
            for (long perSpeaker : KOKORO_SPEAKER_BYTES) {
                if (size % perSpeaker == 0) {
                    return (int) (size / perSpeaker);
                }
            }
        }
        return 1;
    }
}
