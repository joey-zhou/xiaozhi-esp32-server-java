package com.xiaozhi.ai.stt;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaozhi.ai.stt.providers.AliyunSttService;
import com.xiaozhi.ai.stt.providers.FunASRSttService;
import com.xiaozhi.ai.stt.providers.SenseVoiceSttService;
import com.xiaozhi.ai.stt.providers.TencentSttService;
import com.xiaozhi.ai.stt.providers.VolcengineSttService;
import com.xiaozhi.ai.stt.providers.XfyunSttService;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.JsonUtil;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** STT 核心模型与厂商映射不变量：Hotword 解析、SttResult 失败语义、热词格式化、采样率与本地解码预算 */
class SttCoreAndResilienceTest {

    @Test
    void hotwordParseAndLimitEnforceWeightsLengthsDeduplicationAndCaps() {
        assertThat(Hotword.parse(null)).isEmpty();
        assertThat(Hotword.parse("   \n  ")).isEmpty();
        assertThat(Hotword.parse("泽宇\n小米音箱 11\nAirPods Pro\nModel Y 11\n泽宇 99\n泽宇 5"))
                .containsExactly(
                        new Hotword("泽宇", Hotword.DEFAULT_WEIGHT),
                        new Hotword("小米音箱", 11),
                        new Hotword("AirPods Pro", Hotword.DEFAULT_WEIGHT),
                        new Hotword("Model Y", 11),
                        new Hotword("泽宇 99", Hotword.DEFAULT_WEIGHT));

        String tooLong = "长".repeat(Hotword.MAX_TEXT_LENGTH + 1);
        assertThat(Hotword.parse(tooLong + "\n泽宇")).containsExactly(new Hotword("泽宇", Hotword.DEFAULT_WEIGHT));

        String overCap = IntStream.rangeClosed(1, Hotword.MAX_COUNT + 20)
                .mapToObj(i -> "词" + i).collect(Collectors.joining("\n"));
        assertThat(Hotword.parse(overCap)).hasSize(Hotword.MAX_COUNT);

        List<Hotword> three = Hotword.parse("甲\n乙\n丙");
        assertThat(Hotword.limit(three, 2)).containsExactly(
                new Hotword("甲", Hotword.DEFAULT_WEIGHT), new Hotword("乙", Hotword.DEFAULT_WEIGHT));
        assertThat(Hotword.limit(three, 10)).isEqualTo(three);
    }

    @Test
    void sttResultPreservesEmotionAndFailureSemantics() {
        SttResult failed = SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR);
        assertThat(failed.operationFailed()).isTrue();
        assertThat(failed.failureReason()).isEqualTo(SttResult.FAILURE_UPSTREAM_ERROR);
        assertThat(failed.text()).isEmpty();
        assertThat(SttResult.textOnly("").operationFailed()).isFalse();

        SttResult emotional = SttResult.withFullEmotion("今天天气不错", "happy", 0.8, "strong", 0.6);
        assertThat(emotional.withFailure(null)).isSameAs(emotional);
        SttResult marked = emotional.withFailure(SttResult.FAILURE_TIMEOUT);
        assertThat(marked.operationFailed()).isTrue();
        assertThat(marked.text()).isEqualTo("今天天气不错");
        assertThat(marked.emotion()).isEqualTo("happy");
        assertThat(marked.emotionScore()).isEqualTo(0.8);
        assertThat(marked.emotionDegree()).isEqualTo("strong");

        assertThat(SttResult.textOnly("").withFailureIfEmpty(SttResult.FAILURE_TIMEOUT).failureReason())
                .isEqualTo(SttResult.FAILURE_TIMEOUT);
        assertThat(SttResult.textOnly("半句").withFailureIfEmpty(SttResult.FAILURE_TIMEOUT).operationFailed()).isFalse();
        assertThat(failed.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT)).isSameAs(failed);
    }

    @Test
    void providerHotwordMappingSampleRatesAndFailureHandlingWork() {
        List<Hotword> parsed = Hotword.parse("泽宇\n小米音箱 11");
        assertThat((String) ReflectionTestUtils.invokeMethod(TencentSttService.class, "toHotwordList", parsed))
                .isEqualTo("泽宇|10,小米音箱|11");
        assertThat((String) ReflectionTestUtils.invokeMethod(TencentSttService.class, "toHotwordList", List.of())).isNull();
        assertThat((String) ReflectionTestUtils.invokeMethod(TencentSttService.class, "toHotwordList", Hotword.parse("甲,乙\n丙|丁\n泽宇")))
                .isEqualTo("泽宇|10");

        List<Hotword> many = IntStream.rangeClosed(1, 200).mapToObj(i -> new Hotword("词" + i, Hotword.DEFAULT_WEIGHT)).toList();
        assertThat(((String) ReflectionTestUtils.invokeMethod(TencentSttService.class, "toHotwordList", many)).split(",")).hasSize(128);

        JsonNode funStart = JsonUtil.fromJson(
                ReflectionTestUtils.invokeMethod(FunASRSttService.class, "buildSpeakingStart", parsed), JsonNode.class);
        assertThat(funStart.path("mode").asText()).isEqualTo("2pass");
        assertThat(funStart.path("hotwords").isTextual()).isTrue();
        assertThat(JsonUtil.fromJson(funStart.path("hotwords").asText(), JsonNode.class).path("小米音箱").asInt()).isEqualTo(11);
        JsonNode funPlain = JsonUtil.fromJson(
                ReflectionTestUtils.invokeMethod(FunASRSttService.class, "buildSpeakingStart", List.of()), JsonNode.class);
        assertThat(funPlain.has("hotwords")).isFalse();
        assertThat(funPlain.path("wav_format").asText()).isEqualTo("pcm");

        VolcengineSttService volc = new VolcengineSttService(new ConfigBO().setApiKey("k"));
        JsonNode volcCtx = JsonUtil.fromJson(ReflectionTestUtils.invokeMethod(volc, "buildHotwordContext", parsed), JsonNode.class);
        assertThat(volcCtx.path("hotwords")).hasSize(2);
        assertThat(volcCtx.path("hotwords").get(1).has("weight")).isFalse();
        assertThat((String) ReflectionTestUtils.invokeMethod(volc, "buildHotwordContext", List.of())).isNull();
        assertThat(JsonUtil.fromJson(ReflectionTestUtils.invokeMethod(volc, "buildHotwordContext", many), JsonNode.class)
                .path("hotwords")).hasSize(60);

        assertThat((Integer) invoke(AliyunSttService.class, "requiredSampleRate", new Class<?>[]{String.class}, "paraformer-realtime-8k-v2")).isEqualTo(8000);
        assertThat((Integer) invoke(AliyunSttService.class, "requiredSampleRate", new Class<?>[]{String.class}, "Paraformer-Realtime-8K-V2")).isEqualTo(8000);
        assertThat((Integer) invoke(AliyunSttService.class, "requiredSampleRate", new Class<?>[]{String.class}, "paraformer-realtime-v2")).isEqualTo(16000);

        AtomicReference<String> reason = new AtomicReference<>();
        AtomicBoolean released = new AtomicBoolean();
        CountDownLatch latch = new CountDownLatch(2);
        Class<?>[] failSig = {AtomicReference.class, String.class, AtomicBoolean.class, CountDownLatch.class};
        invoke(XfyunSttService.class, "fail", failSig, reason, SttResult.FAILURE_UPSTREAM_ERROR, released, latch);
        invoke(XfyunSttService.class, "fail", failSig, reason, SttResult.FAILURE_TIMEOUT, released, latch);
        assertThat(latch.getCount()).isEqualTo(1);
        assertThat(reason.get()).isEqualTo(SttResult.FAILURE_TIMEOUT);
    }

    @Test
    void senseVoiceTagsConcurrencyAndUnloadedModelErrorsWork() {
        assertThat((String) invoke(SenseVoiceSttService.class, "normalizeTag", new Class<?>[]{String.class}, "<|HAPPY|>")).isEqualTo("happy");
        assertThat((String) invoke(SenseVoiceSttService.class, "normalizeTag", new Class<?>[]{String.class}, "SAD")).isEqualTo("sad");
        assertThat((String) invoke(SenseVoiceSttService.class, "normalizeTag", new Class<?>[]{String.class}, "<||>")).isNull();
        assertThat((String) invoke(SenseVoiceSttService.class, "normalizeTag", new Class<?>[]{String.class}, new Object[]{null})).isNull();

        assertThat((Integer) invoke(SenseVoiceSttService.class, "decodeConcurrency", new Class<?>[]{int.class, int.class}, 8, 1)).isEqualTo(8);
        assertThat((Integer) invoke(SenseVoiceSttService.class, "decodeConcurrency", new Class<?>[]{int.class, int.class}, 8, 2)).isEqualTo(4);
        assertThat((Integer) invoke(SenseVoiceSttService.class, "decodeConcurrency", new Class<?>[]{int.class, int.class}, 8, 4)).isEqualTo(2);
        assertThat((Integer) invoke(SenseVoiceSttService.class, "decodeConcurrency", new Class<?>[]{int.class, int.class}, 1, 4)).isEqualTo(1);

        SenseVoiceSttService unloaded = new SenseVoiceSttService("/nonexistent/sense-voice", 2);
        assertThat(unloaded.stream(Flux.just(new byte[]{1, 2})).failureReason()).isEqualTo(SttResult.FAILURE_LOCAL_ERROR);
        assertThatThrownBy(unloaded::initialize).hasMessageContaining("model directory not found");
        assertThat(unloaded.isModelLoaded()).isFalse();
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(Class<?> type, String name, Class<?>[] paramTypes, Object... args) {
        try {
            var m = type.getDeclaredMethod(name, paramTypes);
            m.setAccessible(true);
            return (T) m.invoke(null, args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
