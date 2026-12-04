package com.xiaozhi.ai.tts;

import com.xiaozhi.ai.tts.providers.AliyunNlsTtsService;
import com.xiaozhi.ai.tts.providers.AliyunTtsService;
import com.xiaozhi.ai.tts.providers.EdgeTtsService;
import com.xiaozhi.ai.tts.providers.MiniMaxTtsService;
import com.xiaozhi.ai.tts.providers.SherpaOnnxTtsService;
import com.xiaozhi.ai.tts.providers.TencentTtsService;
import com.xiaozhi.ai.tts.providers.VolcengineTtsService;
import com.xiaozhi.ai.tts.providers.XfyunTtsService;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.event.AiConfigChangedEvent;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.util.ObjectUtils;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Component
public class TtsServiceFactory {

    private static final int MAX_CACHE_SIZE = 500;
    private static final String DEFAULT_VOICE = "zh-CN-XiaoyiNeural";

    public static final String DEFAULT_PROVIDER = "edge";

    /** 缓存键：provider:configId:voiceName:pitch:speed，按访问顺序做 LRU 淘汰 */
    private final Map<String, TtsService> serviceCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TtsService> eldest) {
                    return size() > MAX_CACHE_SIZE;
                }
            });

    @Resource
    private ProviderTokenClient tokenClient;

    @Resource
    private RuntimePathConfig runtimePathConfig;

    @Resource
    private ConfigService configService;

    public TtsService getDefaultTtsService() {
        var config = new ConfigBO().setProvider(DEFAULT_PROVIDER);
        return getTtsService(config, DEFAULT_VOICE, RoleBO.DEFAULT_TTS_PITCH, RoleBO.DEFAULT_TTS_SPEED);
    }

    /** 获取角色对应的合成服务；未绑配置用 Edge 并保留角色音色，配置停用或不存在时回退默认 Edge 与默认音色 */
    public TtsService getTtsService(RoleBO role) {
        Integer ttsId = role.getTtsId();
        if (ttsId == null || ttsId <= 0) {
            return getTtsService(null, role.getVoiceName(), role.getTtsPitch(), role.getTtsSpeed());
        }
        ConfigBO ttsConfig = configService.getBO(ttsId);
        if (ttsConfig == null || ConfigBO.STATE_DISABLED.equals(ttsConfig.getState())) {
            log.warn("TTS服务配置已停用或不存在，回退默认TTS与默认音色 - Id: {}", ttsId);
            return getDefaultTtsService();
        }
        return getTtsService(ttsConfig, role.getVoiceName(), role.getTtsPitch(), role.getTtsSpeed());
    }

    private String createCacheKey(ConfigBO config, String provider, String voiceName, Double pitch, Double speed) {
        Integer configId = config != null && config.getConfigId() != null ? config.getConfigId() : -1;
        return provider + ":" + configId + ":" + voiceName + ":" + normalizeRate(pitch) + ":" + normalizeRate(speed);
    }

    /** 音调/语速归一化到 1 位小数再入键，同一档内复用实例 */
    private static String normalizeRate(Double rate) {
        return rate == null ? "-" : Double.toString(Math.round(rate * 10) / 10.0);
    }

    public TtsService getTtsService(ConfigBO config, String voiceName, Double pitch, Double speed) {
        ConfigBO finalConfig = !ObjectUtils.isEmpty(config) ? config : new ConfigBO().setProvider(DEFAULT_PROVIDER);
        String cacheKey = createCacheKey(finalConfig, finalConfig.getProvider(), voiceName, pitch, speed);
        TtsService cached = serviceCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        // 建目录放在锁外，computeIfAbsent 内仅构造实例
        ensureOutputPath(runtimePathConfig.resolveAudioDir().toString());
        return serviceCache.computeIfAbsent(cacheKey, k -> createApiService(finalConfig, voiceName, pitch, speed));
    }

    public TtsService createApiService(ConfigBO config, String voiceName, Double pitch, Double speed) {
        String outputPath = runtimePathConfig.resolveAudioDir().toString();
        return switch (config.getProvider()) {
            case "aliyun" -> new AliyunTtsService(config, voiceName, pitch, speed, outputPath);
            case "aliyun-nls" -> new AliyunNlsTtsService(config, voiceName, pitch, speed, outputPath, tokenClient);
            case "volcengine" -> new VolcengineTtsService(config, voiceName, pitch, speed, outputPath);
            case "xfyun" -> new XfyunTtsService(config, voiceName, pitch, speed, outputPath);
            case "minimax" -> new MiniMaxTtsService(config, voiceName, pitch, speed, outputPath);
            case "tencent" -> new TencentTtsService(config, voiceName, pitch, speed, outputPath);
            case "sherpa-onnx" -> new SherpaOnnxTtsService(
                    config, voiceName, pitch, speed, outputPath, runtimePathConfig.resolveTtsModelsDir().toString());
            default -> new EdgeTtsService(voiceName, pitch, speed, outputPath);
        };
    }

    private void ensureOutputPath(String outputPath) {
        File dir = new File(outputPath);
        if (!dir.exists()) {
            dir.mkdirs();
        }
    }

    /** 仅按 configId 清服务缓存与 NLS 客户端，保留 sherpa-onnx 本地模型缓存 */
    public void removeCache(Integer configId) {
        if (configId == null) {
            return;
        }
        AliyunNlsTtsService.clearClientCache(configId);
        String configSegment = String.valueOf(configId);
        // 键格式 provider:configId:voiceName:pitch:speed，voiceName 可能含冒号，只看第二段
        serviceCache.keySet().removeIf(key -> {
            String[] parts = key.split(":", 3);
            return parts.length >= 2 && parts[1].equals(configSegment);
        });
    }

    /** 本进程配置变更失效缓存；跨进程由 RedisSubscriber 转调 {@link #removeCache} */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAiConfigChanged(AiConfigChangedEvent event) {
        if (ConfigBO.TYPE_TTS.equals(event.getConfigType())) {
            removeCache(event.getConfigId());
        }
    }
}
