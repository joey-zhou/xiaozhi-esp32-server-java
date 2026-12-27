package com.xiaozhi.dialogue.playback;

import com.xiaozhi.ai.tts.TtsOverloadException;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.utils.AudioUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** FileSynthesizer 兜底音色切换、整轮沿用/下轮重试、单句插播隔离与情绪透传不变量 */
class SynthesizerTest {

    private static final String S1 = "今天天气不错，出门走走吧。";
    private static final String S2 = "后面这句也要单独成句。";

    @TempDir
    Path tempDir;

    private ChatSession session;
    private Player player;
    private TtsService roleTts;
    private TtsService fallbackTts;
    private final List<Flux<Speech>> played = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        session = mock(ChatSession.class);
        player = mock(Player.class);
        roleTts = ttsMock();
        fallbackTts = ttsMock();
        doAnswer(inv -> {
            played.add(inv.getArgument(0));
            return CompletableFuture.completedFuture(PlaybackResult.COMPLETED);
        }).when(player).play(any(Flux.class), any());
    }

    @Test
    void fallbackEngagesOnFailureOverloadOrEmptyAndStaysForTurnThenResetsNextTurn() throws Exception {
        when(roleTts.textToSpeech(S1))
                .thenThrow(new IllegalStateException("音色下线"))
                .thenThrow(new TtsOverloadException("排队已满"))
                .thenReturn(null);
        when(fallbackTts.textToSpeech(S1)).thenReturn(wav("fb1.wav"), wav("fb2.wav"), wav("fb3.wav"));
        when(fallbackTts.textToSpeech(S2)).thenReturn(wav("fb4.wav"));
        when(roleTts.textToSpeech(S2)).thenReturn(wav("role2.wav"));

        FileSynthesizer synth = new FileSynthesizer(session, roleTts, player, fallbackTts);
        synth.synthesize(Flux.just(S1, S2), new TestReplyTag());
        assertThat(collect(played.get(0))).extracting(Speech::getText).first().isEqualTo(S1);
        assertThat(collect(played.get(1))).extracting(Speech::getText).first().isEqualTo(S2);
        verify(roleTts, never()).textToSpeech(S2);

        // 下一轮恢复尝试角色音色
        played.clear();
        synth.synthesize(Flux.just(S2), new TestReplyTag());
        assertThat(collect(played.getFirst())).extracting(Speech::getText).first().isEqualTo(S2);
        verify(roleTts).textToSpeech(S2);

        // 过载与返回 null 均走兜底
        played.clear();
        synth.synthesize(Flux.just(S1), new TestReplyTag());
        assertThat(collect(played.getFirst())).extracting(Speech::getText).first().isEqualTo(S1);
        played.clear();
        synth.synthesize(Flux.just(S1), new TestReplyTag());
        assertThat(collect(played.getFirst())).extracting(Speech::getText).first().isEqualTo(S1);

        // 无兜底或双双失败保持静默
        played.clear();
        new FileSynthesizer(session, roleTts, player, null).synthesize(Flux.just(S1), new TestReplyTag());
        assertThat(collect(played.getFirst())).isEmpty();
        played.clear();
        when(fallbackTts.textToSpeech(S1)).thenThrow(new IllegalStateException("连不上"));
        new FileSynthesizer(session, roleTts, player, fallbackTts).synthesize(Flux.just(S1), new TestReplyTag());
        assertThat(collect(played.getFirst())).isEmpty();
    }

    @Test
    void singleTextDuringReplyDoesNotDetachReplyOrResetTurnFallback() throws Exception {
        when(roleTts.textToSpeech(S1)).thenThrow(new IllegalStateException("音色下线"));
        when(fallbackTts.textToSpeech(S1)).thenReturn(wav("s1.wav"));
        when(fallbackTts.textToSpeech(S2)).thenReturn(wav("s2.wav"));
        when(roleTts.textToSpeech("请稍等。")).thenReturn(wav("hint.wav"));

        Sinks.Many<String> tokens = Sinks.many().unicast().onBackpressureBuffer();
        FileSynthesizer synth = new FileSynthesizer(session, roleTts, player, fallbackTts);
        synth.synthesize(tokens.asFlux(), new TestReplyTag());

        tokens.tryEmitNext(S1);
        tokens.tryEmitNext(S2.substring(0, 1));
        collect(played.get(0));
        synth.synthesize("请稍等。");
        collect(played.get(1));
        tokens.tryEmitNext(S2.substring(1));
        tokens.tryEmitComplete();

        assertThat(played).hasSize(3);
        assertThat(collect(played.get(2))).extracting(Speech::getText).first().isEqualTo(S2);
        verify(roleTts, never()).textToSpeech(S2);

        Sinks.Many<String> active = Sinks.many().unicast().onBackpressureBuffer();
        synth.synthesize(active.asFlux(), new TestReplyTag());
        synth.synthesize("请稍等。");
        synth.cancel();
        assertThat(active.currentSubscriberCount()).isZero();
        assertThat(synth.isActive()).isFalse();
    }

    @Test
    void sentenceMoodReachesRoleVoiceAndFallback() throws Exception {
        doReturn(wav("happy.wav")).when(roleTts).textToSpeech(S1, "happy");
        FileSynthesizer synth = new FileSynthesizer(session, roleTts, player, fallbackTts);
        synth.synthesize(Flux.just("😊" + S1), new TestReplyTag());
        assertThat(collect(played.getFirst())).isNotEmpty();
        verify(roleTts).textToSpeech(S1, "happy");

        played.clear();
        when(roleTts.textToSpeech(S2)).thenThrow(new IllegalStateException("音色下线"));
        doReturn(wav("fb-happy.wav")).when(fallbackTts).textToSpeech(S2, "happy");
        synth.synthesize(Flux.just("😊" + S2), new TestReplyTag());
        assertThat(collect(played.getFirst())).isNotEmpty();
        verify(fallbackTts).textToSpeech(S2, "happy");
    }

    /** 带情绪的入口是接口默认方法，替身里让它落到按句合成的那个桩上 */
    private static TtsService ttsMock() throws Exception {
        TtsService tts = mock(TtsService.class);
        doAnswer(inv -> tts.textToSpeech(inv.<String>getArgument(0)))
                .when(tts).textToSpeech(anyString(), any());
        return tts;
    }

    private static List<Speech> collect(Flux<Speech> flux) {
        List<Speech> list = flux.collectList().block();
        return list == null ? List.of() : list;
    }

    private Path wav(String name) {
        Path path = tempDir.resolve(name);
        AudioUtils.saveAsWav(path, new byte[3840 * 2]);
        return path;
    }
}
