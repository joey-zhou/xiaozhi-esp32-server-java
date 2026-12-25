package com.xiaozhi.ai.utils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.xiaozhi.ai.utils.LocalInferenceBudget.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AI 公共工具不变量：宽松 JSON 补全、本地推理核预算分配与阿里云百炼域名白名单 */
class AiUtilsTest {

    private static final long IDLE_NANOS = TimeUnit.MINUTES.toNanos(10);

    @Test
    void lenientJsonRepairsTruncationStripsFencesAndAcceptsSloppySyntax() throws Exception {
        assertThat(LenientJson.object("{\"facts\": [\"处于叛逆期\", \"天天玩游戏\"]"))
                .isEqualTo("{\"facts\": [\"处于叛逆期\", \"天天玩游戏\"]}");
        assertThat(LenientJson.object("{\"memory\": [{\"id\": 1, \"text\": \"a\""))
                .isEqualTo("{\"memory\": [{\"id\": 1, \"text\": \"a\"}]}");
        assertThat(LenientJson.complete("{\"facts\": [\"喜欢喝咖")).isEqualTo("{\"facts\": [\"喜欢喝咖\"]}");
        assertThat(LenientJson.complete("{\"facts\": [\"a\", ")).isEqualTo("{\"facts\": [\"a\"]}");

        String quoted = "{\"facts\": [\"括号 { 和 ] 在字符串里\", \"转义 \\\" 引号\"]}";
        assertThat(LenientJson.complete(quoted)).isEqualTo(quoted);
        assertThat(LenientJson.object("```json\n{\"facts\": []}\n```")).isEqualTo("{\"facts\": []}");
        assertThat(LenientJson.object("好的，结果如下：{\"facts\": []} 以上。")).isEqualTo("{\"facts\": []}");
        assertThat(LenientJson.object("抱歉，我无法处理")).isEqualTo("抱歉，我无法处理");
        assertThat(LenientJson.object(null)).isNull();

        String sloppy = "{facts: ['第一条',\n  // 注释\n  \"第二\n行\",],}";
        Map<String, List<String>> parsed = LenientJson.mapper().readValue(sloppy, new TypeReference<>() {
        });
        assertThat(parsed.get("facts")).containsExactly("第一条", "第二\n行");
    }

    @Test
    void localInferenceBudgetSplitsReclaimsAndRespectsTinyMachines() {
        AtomicLong now = new AtomicLong(1);
        LocalInferenceBudget budget = new LocalInferenceBudget(8, IDLE_NANOS, now::get);
        List<Integer> tts = new ArrayList<>();
        List<Integer> stt = new ArrayList<>();
        budget.bind(Kind.TTS, tts::add);
        budget.bind(Kind.STT, stt::add);

        budget.touch(Kind.TTS);
        assertThat(tts).containsExactly(6);

        budget.touch(Kind.STT);
        assertThat(tts).containsExactly(6, 2);
        assertThat(stt).containsExactly(5);

        now.addAndGet(IDLE_NANOS + 1);
        budget.touch(Kind.TTS);
        assertThat(tts).containsExactly(6, 2, 6);

        for (int i = 0; i < 20; i++) {
            now.addAndGet(TimeUnit.SECONDS.toNanos(30));
            budget.touch(Kind.TTS);
        }
        assertThat(tts).containsExactly(6, 2, 6);

        LocalInferenceBudget unbound = new LocalInferenceBudget(8, IDLE_NANOS, now::get);
        List<Integer> onlyTts = new ArrayList<>();
        unbound.bind(Kind.TTS, onlyTts::add);
        unbound.touch(Kind.STT);
        assertThat(unbound.coresFor(Kind.TTS)).isEqualTo(2);
        assertThat(unbound.coresFor(Kind.STT)).isEqualTo(6);
        unbound.touch(Kind.TTS);
        assertThat(onlyTts).containsExactly(2);

        LocalInferenceBudget tiny = new LocalInferenceBudget(1, IDLE_NANOS, now::get);
        tiny.touch(Kind.STT);
        tiny.touch(Kind.TTS);
        assertThat(tiny.coresFor(Kind.STT)).isEqualTo(1);
        assertThat(tiny.coresFor(Kind.TTS)).isEqualTo(1);
    }

    @Test
    void dashScopeEndpointsAcceptBlankInternationalAndWorkspaceHosts() {
        assertThat(DashScopeEndpoints.inference(null)).isEqualTo("wss://dashscope.aliyuncs.com/api-ws/v1/inference/");
        assertThat(DashScopeEndpoints.realtime(" ")).isEqualTo("wss://dashscope.aliyuncs.com/api-ws/v1/realtime");
        assertThat(DashScopeEndpoints.realtime("wss://dashscope-intl.aliyuncs.com"))
                .isEqualTo("wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime");
        assertThat(DashScopeEndpoints.inference("wss://ws-abc123.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference"))
                .isEqualTo("wss://ws-abc123.cn-beijing.maas.aliyuncs.com/api-ws/v1/inference/");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "https://dashscope.aliyuncs.com",
        "wss://evil.example.com",
        "wss://dashscope.aliyuncs.com.evil.com",
        "wss://user:pass@dashscope.aliyuncs.com",
        "wss://dashscope.aliyuncs.com:8443",
        "wss://dashscope.aliyuncs.com/?next=evil",
        "wss://maas.aliyuncs.com.evil.com",
        "not a url",
    })
    void dashScopeEndpointsRejectUntrustedUrls(String apiUrl) {
        assertThatThrownBy(() -> DashScopeEndpoints.realtime(apiUrl))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dashscope-intl");
    }
}
