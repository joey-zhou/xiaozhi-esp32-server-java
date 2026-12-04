package com.xiaozhi.ai.stt;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.port.ProviderTokenClient;
import com.xiaozhi.config.service.ConfigService;
import com.xiaozhi.event.AiConfigChangedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SttServiceFactory 并发单例缓存、角色回退、本地默认模型报错、临时实例隔离与配置变更失效 */
class SttServiceFactoryTest {

    @TempDir
    Path tempDir;

    @Test
    void concurrentLookupSharesOneInstancePerConfigAndTransientIsolatesCache() throws Exception {
        ConcurrentLinkedQueue<ConfigBO> creations = new ConcurrentLinkedQueue<>();
        SttServiceFactory concurrentFactory = new SttServiceFactory() {
            @Override
            public SttService createApiService(ConfigBO config) {
                creations.add(config);
                return new StubStt();
            }
        };

        int threads = 32;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Set<SttService> resolved = Collections.newSetFromMap(Collections.synchronizedMap(new IdentityHashMap<>()));
        IntStream.range(0, threads).forEach(i -> Thread.startVirtualThread(() -> {
            try {
                start.await();
                resolved.add(concurrentFactory.getSttService(new ConfigBO().setProvider("aliyun").setConfigId(9)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }));
        start.countDown();
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(creations).hasSize(1);
        assertThat(resolved).hasSize(1);
        assertThat(concurrentFactory.getSttService(new ConfigBO().setProvider("aliyun").setConfigId(1)))
                .isNotSameAs(concurrentFactory.getSttService(new ConfigBO().setProvider("aliyun").setConfigId(2)));

        SttServiceFactory real = new SttServiceFactory();
        ReflectionTestUtils.setField(real, "tokenClient", mock(ProviderTokenClient.class));
        ConfigBO cfg = new ConfigBO().setConfigId(7).setConfigType("stt").setProvider("aliyun-nls").setApiKey("k");
        SttService transientOne = real.createTransientSttService(cfg);
        assertThat(transientOne).isNotNull();
        assertThat(serviceCache(real)).isEmpty();
        SttService cached = real.getSttService(cfg);
        assertThat(real.createTransientSttService(cfg)).isNotSameAs(cached).isNotSameAs(transientOne);
        assertThat(real.getSttService(cfg)).isSameAs(cached);

        serviceCache(real).put("funasr:8", mock(SttService.class));
        real.onAiConfigChanged(new AiConfigChangedEvent(this, "stt", 7));
        real.onAiConfigChanged(new AiConfigChangedEvent(this, "tts", 8));
        assertThat(serviceCache(real)).containsOnlyKeys("funasr:8");
    }

    @Test
    void roleResolutionAndMissingLocalModelErrorsWork() {
        ConfigService configService = mock(ConfigService.class);
        List<String> creations = new ArrayList<>();
        AtomicBoolean localMissing = new AtomicBoolean();
        SttServiceFactory factory = new SttServiceFactory() {
            @Override
            public SttService createApiService(ConfigBO config) {
                if (localMissing.get() && config.getConfigId() == -1) {
                    throw new IllegalStateException("本地语音识别不可用");
                }
                creations.add(config.getProvider() + ":" + config.getConfigId());
                return mock(SttService.class);
            }
        };
        ReflectionTestUtils.setField(factory, "configService", configService);
        ReflectionTestUtils.setField(factory, "localDefaultProvider", "sherpa-onnx");

        factory.getSttService(role(null));
        when(configService.getBO(40)).thenReturn(new ConfigBO().setConfigId(40).setProvider("aliyun").setState(ConfigBO.STATE_ENABLED));
        factory.getSttService(role(40));
        when(configService.getBO(41)).thenReturn(new ConfigBO().setConfigId(41).setProvider("aliyun").setState(ConfigBO.STATE_DISABLED));
        factory.getSttService(role(41));
        when(configService.getBO(42)).thenReturn(null);
        factory.getSttService(role(42));
        assertThat(creations).containsExactly("sherpa-onnx:-1", "aliyun:40");

        localMissing.set(true);
        SttServiceFactory brokenDefault = new SttServiceFactory() {
            @Override
            public SttService createApiService(ConfigBO config) {
                throw new IllegalStateException("本地语音识别不可用");
            }
        };
        ReflectionTestUtils.setField(brokenDefault, "configService", configService);
        assertThat(brokenDefault.getSttService(role(42))).isNull();
        assertThat(brokenDefault.getSttService(role(null))).isNull();

        SttServiceFactory local = new SttServiceFactory();
        RuntimePathConfig paths = new RuntimePathConfig();
        paths.setSenseVoiceModelDir(tempDir.resolve("sense-voice").toString());
        paths.setVoskModelDir(tempDir.resolve("vosk-model").toString());
        paths.setNativeLibDir(tempDir.resolve("lib").toString());
        ReflectionTestUtils.setField(local, "runtimePathConfig", paths);
        ReflectionTestUtils.setField(local, "tokenClient", mock(ProviderTokenClient.class));
        local.initializeDefaultSttService();
        assertThatThrownBy(local::getDefaultSttService)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("SenseVoice").hasMessageContaining("Vosk");
        assertThatThrownBy(() -> local.getSttService(new ConfigBO().setProvider("sherpa-onnx").setConfigId(3)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("sherpa-onnx");
        assertThatThrownBy(() -> local.getSttService(new ConfigBO().setProvider("").setConfigId(4)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("本地语音识别不可用");
        assertThatThrownBy(() -> local.getSttService(new ConfigBO().setProvider("nope").setConfigId(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(SttServiceFactory.SENSE_VOICE_PROVIDER).isEqualTo("sherpa-onnx");
    }

    private static RoleBO role(Integer sttId) {
        RoleBO role = new RoleBO();
        role.setRoleName("小智");
        role.setSttId(sttId);
        return role;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, SttService> serviceCache(SttServiceFactory factory) {
        return (Map<String, SttService>) ReflectionTestUtils.getField(factory, "serviceCache");
    }

    private static final class StubStt implements SttService {
        @Override
        public String getProviderName() {
            return "stub";
        }

        @Override
        public SttResult stream(Flux<byte[]> audioSink) {
            return null;
        }
    }
}
