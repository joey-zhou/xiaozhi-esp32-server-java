package com.xiaozhi.ai.tts;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** SpeechText 文本清洗/表情情绪/增补平面保护与 SpeechTokenFilter 跨 token 括号/标签/链接过滤 */
class SpeechTextTest {

    private static String speech(String text) {
        return SpeechText.processSentence(text, new ArrayList<>());
    }

    private static String filterJoin(String... tokens) {
        return String.join("", SpeechTokenFilter.apply(Flux.fromArray(tokens)).collectList().block());
    }

    @Test
    void cleansMarkdownParenthesesAndMetaTagsWhilePreservingOrdinaryText() {
        assertThat(speech("详情见[官方文档](https://example.com/a_b-c)。")).isEqualTo("详情见官方文档。");
        assertThat(speech("这是图片![示意图](https://example.com/x.png)好看吧")).isEqualTo("这是图片好看吧");
        assertThat(speech("执行 `npm install` 就好")).isEqualTo("执行 npm install 就好");
        assertThat(speech("```java\n你好\n```")).isEqualTo("你好");
        assertThat(speech("- 第一条\n- 第二条")).isEqualTo("第一条 第二条");
        assertThat(speech("1. 先这样\n2. 再那样")).isEqualTo("先这样 再那样");
        assertThat(speech("> 引用的话")).isEqualTo("引用的话");
        assertThat(speech("这很**重要**，也很~~不重要~~，还有_强调_")).isEqualTo("这很重要，也很不重要，还有强调");
        assertThat(speech("上文\n---\n下文")).isEqualTo("上文 下文");
        assertThat(speech("今天天气不错，你说呢？")).isEqualTo("今天天气不错，你说呢？");

        assertThat(speech("（她眨了眨眼睛）你别难过啦")).isEqualTo("你别难过啦");
        assertThat(speech("这是英文 (aside) 括号")).isEqualTo("这是英文 括号");
        assertThat(speech("（指尖划过空气，")).isEqualTo("（指尖划过空气，");

        assertThat(speech("[neutral] 你刚刚在说什么？")).isEqualTo("你刚刚在说什么？");
        assertThat(speech("[2026-09-02T13:51:42][happy] 今天真开心")).isEqualTo("今天真开心");
        assertThat(speech("[1] 第一点 [API] [apple] arr[index] [here]"))
                .isEqualTo("[1] 第一点 [API] [apple] arr[index] [here]");
    }

    @Test
    void extractsMoodAndPreservesSupplementaryPlaneAndCjkExtBCodePoints() {
        List<String> moods = new ArrayList<>();
        assertThat(SpeechText.processSentence("**太好了**😀", moods)).isEqualTo("太好了");
        assertThat(moods).containsExactly("laughing");

        String supplementary = "公式𝐀和𫝀及𠀋结束";
        List<String> emptyMoods = new ArrayList<>();
        String result = SpeechText.processSentence(supplementary, emptyMoods);
        assertThat(result).isEqualTo(supplementary);
        assertThat(emptyMoods).isEmpty();
        assertThat(SpeechText.isEmoji(0x20000)).isFalse();
        assertThat(result.codePoints().noneMatch(cp -> cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE))
                .isTrue();
    }

    @Test
    void tokenFilterHandlesSplitParenthesesMetaTagsLinksAndHoldLimits() {
        assertThat(filterJoin("（轻轻", "歪头，声音", "带着点俏皮）", "你好呀")).isEqualTo("你好呀");
        assertThat(SpeechTokenFilter.apply(Flux.just("你好（", "笑）", "呀")).collectList().block())
                .containsExactly("你好", "呀");
        assertThat(filterJoin("[", "neutral", "] 你刚刚", "在说什么？")).isEqualTo("你刚刚在说什么？");
        assertThat(SpeechTokenFilter.apply(Flux.just("[", "1", "] 第一点")).collectList().block())
                .containsExactly("[1] 第一点");
        assertThat(filterJoin("详情见[", "官方文档", "](https", "://example.com/a)", "。")).isEqualTo("详情见官方文档。");
        assertThat(filterJoin("看图![示意", "图](https://example.com/x.png)好看吧")).isEqualTo("看图好看吧");
        assertThat(filterJoin("小明（他的同学[注1]", "很调皮）说你好")).isEqualTo("小明说你好");

        String longTail = "一".repeat(SpeechTokenFilter.MAX_HOLD_CHARS);
        assertThat(filterJoin("（", longTail)).isEqualTo("（" + longTail);
        assertThat(filterJoin("这句话（没有闭合")).isEqualTo("这句话（没有闭合");
        assertThat(SpeechTokenFilter.apply(Flux.just("", "（笑）")).collectList().block()).isEmpty();
    }
}
