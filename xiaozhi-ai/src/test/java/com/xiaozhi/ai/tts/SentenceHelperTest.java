package com.xiaozhi.ai.tts;

import org.junit.jupiter.api.Test;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** SentenceHelper 分句状态机：跨 token 引号闭合、停顿/冒号/换行/表情/括号切句、英文句点保护与流式取消传播 */
class SentenceHelperTest {

    @Test
    void quotesPauseColonNewlineEmojiAndParenthesesWorkAcrossTokens() {
        SentenceHelper quoted = new SentenceHelper();
        assertThat(quoted.take("你好呀今天天气不错。")).isEmpty();
        assertThat(texts(quoted.take("”明天见"))).containsExactly("你好呀今天天气不错。”");
        assertThat(quoted.take().text()).isEqualTo("明天见");

        SentenceHelper split = new SentenceHelper();
        assertThat(texts(split.take("你好呀今天天气不错。明天"))).containsExactly("你好呀今天天气不错。");
        assertThat(split.take().text()).isEqualTo("明天");

        SentenceHelper marks = new SentenceHelper();
        assertThat(marks.take("短，")).isEmpty();
        assertThat(texts(marks.take("这是一段较长的话，"))).containsExactly("短，这是一段较长的话，");
        assertThat(texts(marks.take("下面是重点内容："))).containsExactly("下面是重点内容：");
        assertThat(texts(marks.take("这是一段够长的文字\n"))).containsExactly("这是一段够长的文字");
        assertThat(texts(marks.take("今天天气真是不错啊（很晴朗）"))).containsExactly("今天天气真是不错啊");

        List<SentenceResult> emoji = new SentenceHelper().take("今天天气真是不错啊😊");
        assertThat(emoji).singleElement().extracting(SentenceResult::text, SentenceResult::mood)
                .containsExactly("今天天气真是不错啊", "happy");

        SentenceHelper shortClean = new SentenceHelper();
        assertThat(shortClean.take("今天天气真不错😊")).isEmpty();
        assertThat(shortClean.take("，真舒服")).singleElement()
                .extracting(SentenceResult::text, SentenceResult::mood)
                .containsExactly("今天天气真不错，", "happy");
    }

    @Test
    void periodsDomainsDecimalsAndWhitespaceBuffersAreHandledSafely() {
        SentenceHelper eng = new SentenceHelper();
        assertThat(texts(eng.take("This is a fairly long sentence. And here comes the next one.")))
                .containsExactly("This is a fairly long sentence.");
        assertThat(eng.take().text()).isEqualTo("And here comes the next one.");

        SentenceHelper dec = new SentenceHelper();
        assertThat(dec.take("圆周率大约等于3.14159这个值")).isEmpty();
        assertThat(dec.take().text()).isEqualTo("圆周率大约等于3.14159这个值");

        SentenceHelper domain = new SentenceHelper();
        assertThat(domain.take("请访问 example.com 和 U.S.A 查看详情")).isEmpty();
        assertThat(domain.take().text()).contains("example.com", "U.S.A");

        SentenceHelper boundarySplit = new SentenceHelper();
        assertThat(boundarySplit.take("This is a fairly long sentence.")).isEmpty();
        assertThat(boundarySplit.take(" Next.")).hasSize(1);

        SentenceHelper version = new SentenceHelper();
        assertThat(version.take("Version is 1.")).isEmpty();
        assertThat(version.take("2.3 released")).isEmpty();

        SentenceHelper blank = new SentenceHelper();
        assertThat(blank.take(null)).isEmpty();
        assertThat(blank.take("")).isEmpty();
        assertThat(blank.take("        \n")).isEmpty();
        assertThat(blank.take().text()).isEmpty();
        blank.take("接着说正经内容。");
        assertThat(blank.take().text()).isEqualTo("接着说正经内容。");
    }

    @Test
    void convertPropagatesCancelAndFlushesTailOnComplete() {
        AtomicBoolean cancelled = new AtomicBoolean();
        Disposable sub = new SentenceHelper()
                .convert(Flux.<String>never().doOnCancel(() -> cancelled.set(true)))
                .subscribe();
        sub.dispose();
        assertThat(cancelled).isTrue();

        List<SentenceResult> out = new SentenceHelper()
                .convert(Flux.just("你好呀今天", "天气真不错"))
                .collectList().block();
        assertThat(out).singleElement().extracting(SentenceResult::text).isEqualTo("你好呀今天天气真不错");
    }

    private static List<String> texts(List<SentenceResult> results) {
        return results.stream().map(SentenceResult::text).toList();
    }
}
