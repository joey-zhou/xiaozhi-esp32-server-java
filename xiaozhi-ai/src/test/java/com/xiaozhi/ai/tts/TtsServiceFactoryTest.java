package com.xiaozhi.ai.tts;

import com.k2fsa.sherpa.onnx.OfflineTts;
import com.xiaozhi.ai.tts.providers.SherpaOnnxTtsService;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.resp.SherpaVoiceResp;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.event.AiConfigChangedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** TtsServiceFactory 角色回退、两级缓存隔离（保留 sherpa 模型实例）与 SherpaVoiceProbe 扫描缓存不变量 */
class TtsServiceFactoryTest {

    private static final String MODEL_CACHE_KEY = "/opt/xiaozhi/models/tts/vits-melo-tts-zh_en:vits";
    private static final String SHERPA_SERVICE_KEY = "sherpa-onnx:7:vits-melo-tts-zh_en:vits:0:1.0:1.0:null";
    private static final String EDGE_SERVICE_KEY = "edge:8:zh-CN-XiaoyiNeural:1.0:1.0:null";

    @TempDir
    Path tempDir;

    @AfterEach
    void clearSharedModelCache() {
        sherpaModelCache().remove(MODEL_CACHE_KEY);
    }

    @Test
    void roleRoutingFallsBackToDefaultEdgeVoiceWhenDisabledOrDeleted() {
        ConfigService configService = mock(ConfigService.class);
        List<String> creations = new ArrayList<>();
        RuntimePathConfig paths = new RuntimePathConfig();
        paths.setDataDir(tempDir.toString());

        TtsServiceFactory factory = new TtsServiceFactory() {
            @Override
            public TtsService createApiService(ConfigBO config, String voiceName, Double pitch, Double speed) {
                creations.add(config.getProvider() + ":" + config.getConfigId() + ":" + voiceName);
                return mock(TtsService.class);
            }
        };
        ReflectionTestUtils.setField(factory, "configService", configService);
        ReflectionTestUtils.setField(factory, "runtimePathConfig", paths);

        RoleBO aliyunRole = new RoleBO();
        aliyunRole.setTtsId(30);
        aliyunRole.setVoiceName("longxiaochun");

        when(configService.getBO(30)).thenReturn(new ConfigBO().setConfigId(30).setProvider("aliyun").setState(ConfigBO.STATE_DISABLED));
        assertThat(factory.getTtsService(aliyunRole)).isSameAs(factory.getDefaultTtsService());

        when(configService.getBO(30)).thenReturn(null);
        assertThat(factory.getTtsService(aliyunRole)).isSameAs(factory.getDefaultTtsService());

        when(configService.getBO(30)).thenReturn(new ConfigBO().setConfigId(30).setProvider("aliyun").setState(ConfigBO.STATE_ENABLED));
        factory.getTtsService(aliyunRole);

        RoleBO edgeRole = new RoleBO();
        edgeRole.setTtsId(-1);
        edgeRole.setVoiceName("zh-CN-XiaoxiaoNeural");
        factory.getTtsService(edgeRole);

        assertThat(creations).containsExactly(
                "edge:null:zh-CN-XiaoyiNeural",
                "aliyun:30:longxiaochun",
                "edge:null:zh-CN-XiaoxiaoNeural");
        verify(configService, never()).getBO(-1);
    }

    @Test
    void cacheEvictionDropsServiceInstancesButPreservesLoadedSherpaModel() {
        OfflineTts model = mock(OfflineTts.class);
        sherpaModelCache().put(MODEL_CACHE_KEY, model);

        TtsServiceFactory factory = new TtsServiceFactory();
        Map<String, TtsService> cache = serviceCache(factory);
        cache.put(SHERPA_SERVICE_KEY, mock(TtsService.class));
        cache.put(EDGE_SERVICE_KEY, mock(TtsService.class));

        factory.onAiConfigChanged(new AiConfigChangedEvent(this, "tts", 7));
        factory.onAiConfigChanged(new AiConfigChangedEvent(this, "stt", 8));

        assertThat(cache).containsOnlyKeys(EDGE_SERVICE_KEY);
        assertThat(sherpaModelCache()).containsEntry(MODEL_CACHE_KEY, model);
        verify(model, never()).release();
    }

    @Test
    void sherpaVoiceProbeDerivesKokoroSpeakersAndCachesWithinTtl() throws Exception {
        Path v1Dir = Files.createDirectory(tempDir.resolve("kokoro-multi-lang-v1_0"));
        Files.write(v1Dir.resolve("voices.bin"), new byte[54 * 510 * 256 * 4]);
        Path v019Dir = Files.createDirectory(tempDir.resolve("kokoro-en-v0_19"));
        Files.write(v019Dir.resolve("voices.bin"), new byte[11 * 511 * 256 * 4]);
        Path brokenDir = Files.createDirectory(tempDir.resolve("kokoro-broken"));
        Files.write(brokenDir.resolve("voices.bin"), new byte[]{1, 2, 3, 0, 4, 5});

        SherpaVoiceProbe probe = new SherpaVoiceProbe();
        RuntimePathConfig paths = mock(RuntimePathConfig.class);
        when(paths.resolveTtsModelsDir()).thenReturn(tempDir);
        ReflectionTestUtils.setField(probe, "runtimePathConfig", paths);

        List<SherpaVoiceResp> first = probe.listVoices();
        List<SherpaVoiceResp> second = probe.listVoices();
        assertThat(second).isSameAs(first);
        assertThat(first).hasSize(54 + 11 + 1);
        assertThat(first).anyMatch(v -> "kokoro-multi-lang-v1_0:kokoro:53".equals(v.getValue()));
        assertThat(first).anyMatch(v -> "kokoro-broken:kokoro:0".equals(v.getValue()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, OfflineTts> sherpaModelCache() {
        return (Map<String, OfflineTts>) ReflectionTestUtils.getField(SherpaOnnxTtsService.class, "ttsCache");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, TtsService> serviceCache(TtsServiceFactory factory) {
        return (Map<String, TtsService>) ReflectionTestUtils.getField(factory, "serviceCache");
    }
}
