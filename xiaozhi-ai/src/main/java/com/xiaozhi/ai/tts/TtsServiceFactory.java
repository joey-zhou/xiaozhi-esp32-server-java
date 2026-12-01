package com.xiaozhi.ai.tts;

import com.xiaozhi.event.AiConfigChangedEvent;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.port.ProviderTokenClient;
import com.xiaozhi.ai.tts.providers.*;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.config.service.ConfigService;

import jakarta.annotation.Resource;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component
public class TtsServiceFactory {

    // instruction 是自由文本，键的组合数没有上限，必须给个硬上限兜底
    private static final int MAX_SERVICE_CACHE_SIZE = 500;

    /**
     * 缓存已初始化的服务：键为"provider:configId:voiceName:pitch:speed:instruction"格式。
     * LinkedHashMap 按访问顺序做 LRU，超过上限自动淘汰最久未用的实例；removeCache 按
     * provider+configId 前缀做的精确失效逻辑不变，两种失效方式互不影响、互为补充。
     */
    private final Map<String, TtsService> serviceCache = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, TtsService> eldest) {
                    return size() > MAX_SERVICE_CACHE_SIZE;
                }
            });

    @Resource
    private ProviderTokenClient tokenClient;

    @Resource
    private RuntimePathConfig runtimePathConfig;

    @Resource
    private ConfigService configService;
    // 默认服务提供商名称
    public static final String DEFAULT_PROVIDER = "edge";

    // 默认 EDGE TTS 服务默认语音名称
    private static final String DEFAULT_VOICE = "zh-CN-XiaoyiNeural";

    /**
     * 获取默认TTS服务
     */
    public TtsService getDefaultTtsService() {
        var config = new ConfigBO().setProvider(DEFAULT_PROVIDER);
        return getTtsService(config, TtsServiceFactory.DEFAULT_VOICE, 1.0, 1.0);
    }

    /**
     * 角色用的合成服务。没绑配置时用 Edge，角色选的音色本来就是 Edge 的音色，照常带上；
     * 绑定的配置停用或已不存在时回退默认 Edge，但<b>不能带角色原来的音色名</b>：
     * 那是别家厂商的音色（如阿里的 longxiaochun），Edge 不认识就合成不出声音，回退等于没回退
     */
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

    // 创建缓存键（包含pitch和speed）
    private String createCacheKey(ConfigBO config, String provider, String voiceName, Double pitch, Double speed) {
        Integer configId = -1;
        if (config != null && config.getConfigId() != null) {
            configId = config.getConfigId();
        }
        return provider + ":" + configId + ":" + voiceName + ":" + normalizeRate(pitch) + ":" + normalizeRate(speed);
    }

    /**
     * 音调/语速归一化到 1 位小数再入键。合成效果分不出比这更细的差异，
     * 不归一化的话每个小数位都会占一条缓存；同一档内复用先建好的实例。
     */
    private static String normalizeRate(Double rate) {
        return rate == null ? "-" : Double.toString(Math.round(rate * 10) / 10.0);
    }

    /**
     * 根据配置获取TTS服务（带pitch和speed参数）
     */
    public TtsService getTtsService(ConfigBO config, String voiceName, Double pitch, Double speed) {
        final ConfigBO finalConfig = !ObjectUtils.isEmpty(config) ? config : new ConfigBO().setProvider(DEFAULT_PROVIDER);
        String provider = finalConfig.getProvider();
        String cacheKey = createCacheKey(finalConfig, provider, voiceName, pitch, speed);
        TtsService cached = serviceCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        // 建目录放在锁外，锁里只 new
        ensureOutputPath(runtimePathConfig.resolveAudioDir().toString());
        return serviceCache.computeIfAbsent(cacheKey,
                k -> createApiService(finalConfig, voiceName, pitch, speed));
    }

    /**
     * 根据配置创建API类型的TTS服务，只 new 不做 IO
     */
    public TtsService createApiService(ConfigBO config, String voiceName, Double pitch, Double speed) {
        String outputPath = runtimePathConfig.resolveAudioDir().toString();

        TtsService ttsService = switch (config.getProvider()) {
            case "aliyun" -> new AliyunTtsService(config, voiceName, pitch, speed, outputPath);
            case "aliyun-nls" -> {
                yield new AliyunNlsTtsService(config, voiceName, pitch, speed, outputPath, tokenClient);
            }
            case "volcengine" -> new VolcengineTtsService(config, voiceName, pitch, speed, outputPath);
            case "xfyun" -> new XfyunTtsService(config, voiceName, pitch, speed, outputPath);
            case "minimax" -> new MiniMaxTtsService(config, voiceName, pitch, speed, outputPath);
            case "tencent" -> new TencentTtsService(config, voiceName, pitch, speed, outputPath);
            case "sherpa-onnx" -> new SherpaOnnxTtsService(
                    config,
                    voiceName,
                    pitch,
                    speed,
                    outputPath,
                    runtimePathConfig.resolveTtsModelsDir().toString()
            );
            default -> new EdgeTtsService(voiceName, pitch, speed, outputPath);
        };
        return ttsService;
    }

    private void ensureOutputPath(String outputPath) {
        File dir = new File(outputPath);
        if (!dir.exists()) dir.mkdirs();
    }

    /**
     * 清除这份配置的服务实例。只认 configId：配置可能刚把 provider 改掉，按新 provider 找不到旧实例。
     * <p>
     * 不清理 sherpa-onnx 的本地模型缓存。模型实例只由音色里的模型目录决定，与配置无关；
     * 且释放模型会 delete native 指针，与正在执行的合成并发即 use-after-free 崩进程。
     */
    public void removeCache(Integer configId) {
        if (configId == null) {
            return;
        }
        // 旧 provider 是 aliyun-nls 时它的 NlsClient 另存一份；对不存在的 configId 是 no-op
        AliyunNlsTtsService.clearClientCache(configId);
        String configSegment = String.valueOf(configId);
        // 键格式 provider:configId:voiceName:pitch:speed，voiceName 可能含冒号，只看第二段
        serviceCache.keySet().removeIf(key -> {
            String[] parts = key.split(":", 3);
            return parts.length >= 2 && parts[1].equals(configSegment);
        });
    }

    /** 本进程内的配置变更；对话进程那侧由 RedisSubscriber 转调 {@link #removeCache} */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onAiConfigChanged(AiConfigChangedEvent event) {
        if (ConfigBO.TYPE_TTS.equals(event.getConfigType())) {
            removeCache(event.getConfigId());
        }
    }
}
